// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.ClassLoading;
import com.guicedee.client.utils.Discovery;
import com.guicedee.client.Environment;

import com.guicedee.rest.services.GuiceRestInjectionProvider;
import io.github.classgraph.ClassInfo;
import io.github.classgraph.ScanResult;
import jakarta.ws.rs.ApplicationPath;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Application;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;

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
                .filter(JakartaWsScanner::isDiscoverable)
                .filter(type -> matchesPackage(type.getPackageName(), packageFilter))
                .toList();
    }

    /**
     * Resources are discovered only at top level, but a public static member class that is an
     * {@link Application} with an {@link ApplicationPath} is a deployable application too: archives
     * commonly declare theirs next to the test or resource that uses it.
     */
    public static boolean isDiscoverable(Class<?> type) {
        if (type.getEnclosingClass() == null) return true;
        int modifiers = type.getModifiers();
        return type.isMemberClass() && Modifier.isStatic(modifiers) && Modifier.isPublic(modifiers)
                && type.isAnnotationPresent(ApplicationPath.class) && Application.class.isAssignableFrom(type);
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
        Set<Class<?>> resourceClasses = new LinkedHashSet<>();
        addScannedResources(scanResult.getClassesWithAnnotation(ApplicationPath.class), packageFilter, resourceClasses);
        addScannedResources(scanResult.getClassesWithAnnotation(Path.class), packageFilter, resourceClasses);
        return new ArrayList<>(resourceClasses);
    }

    private static void addScannedResources(Iterable<ClassInfo> classes, String packageFilter, Set<Class<?>> resources) {
        for (ClassInfo candidate : classes) {
            if (!matchesPackage(candidate.getPackageName(), packageFilter) || candidate.isAbstract()
                    || candidate.isInterface() || candidate.isNestedClass() || candidate.isStatic()) {
                continue;
            }
            try {
                resources.add(ClassLoading.loadClass(candidate));
            } catch (Exception failure) {
                log.debug("Skipping REST resource class {} because it could not be loaded", candidate.getName(), failure);
            }
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong SCANS = new java.util.concurrent.atomic.AtomicLong();

    /** The number of resource class scans performed so far; a diagnostic that shows scans are not repeated per request. */
    public static long scansPerformed() {
        return SCANS.get();
    }

    /**
     * Scans a resource class for resource methods and subresource locators.
     *
     * @param resourceClass The resource class
     * @return A list of resource methods
     */
    public static List<Method> scanForResourceMethods(Class<?> resourceClass) {
        SCANS.incrementAndGet();
        List<Method> resourceMethods = new ArrayList<>();

        // Get all public methods
        Method[] methods = resourceClass.getMethods();

        for (Method method : methods) {
            if (method.isBridge() || method.isSynthetic()) continue;
            var annotated = annotatedDeclaration(resourceClass, method);
            if (HttpMethodHandler.hasHttpMethodAnnotation(annotated) || annotated.isAnnotationPresent(Path.class)) {
                if (!resourceMethods.contains(annotated)) resourceMethods.add(annotated);
            }
        }

        return resourceMethods;
    }

    /**
     * The declaration whose annotations apply to a resource method: the method itself when it carries any Jakarta
     * REST annotation, otherwise the first superclass or interface method it overrides that does. Invoking that
     * declaration on the resource instance still runs the override.
     */
    private static Method annotatedDeclaration(Class<?> resourceClass, Method method) {
        if (hasJakartaAnnotation(method)) return method;
        var pending = new ArrayDeque<Class<?>>();
        var seen = new HashSet<Class<?>>();
        for (Class<?> type = resourceClass; type != null; type = type.getSuperclass()) pending.add(type);
        while (!pending.isEmpty()) {
            var type = pending.poll();
            if (!seen.add(type)) continue;
            for (var inherited : type.getInterfaces()) pending.add(inherited);
            if (type == method.getDeclaringClass() && type != resourceClass) {
                // keep walking: the declaring class may itself override an annotated declaration
            }
            try {
                var candidate = type.getDeclaredMethod(method.getName(), method.getParameterTypes());
                if (candidate != method && hasJakartaAnnotation(candidate)) return candidate;
            } catch (NoSuchMethodException absent) {
                // not declared here
            }
        }
        return method;
    }

    private static boolean hasJakartaAnnotation(Method method) {
        for (var annotation : method.getAnnotations()) {
            var type = annotation.annotationType();
            if (type.getName().startsWith("jakarta.ws.rs.") || type.isAnnotationPresent(jakarta.ws.rs.HttpMethod.class)) {
                return true;
            }
        }
        for (var annotations : method.getParameterAnnotations()) {
            for (var annotation : annotations) {
                if (annotation.annotationType().getName().startsWith("jakarta.ws.rs.")) return true;
            }
        }
        return false;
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
        } catch (Exception failure) {
            log.error("Failed to create resource instance for class: {}", resourceClass.getName(), failure);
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
        private boolean located;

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
            var copy = new ResourceInfo(resourceClass, PathHandler.appendPath(context, basePath), resourceMethods,
                    applicationClass, singleton, providers);
            copy.located = located;
            return copy;
        }

        /** Marks the resource as returned by a sub-resource locator, whose fields the runtime never sets. */
        ResourceInfo located() {
            this.located = true;
            return this;
        }

        boolean isLocated() {
            return located;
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

        /**
         * The resource instance for one request: a registered singleton, an instance built through a constructor
         * whose parameters are request parameters, or an instance created by the injector.
         */
        Object getResourceInstance(io.vertx.ext.web.RoutingContext context) throws Exception {
            if (singleton != null) return singleton;
            if (located) return context.get(OperationRegistry.LOCATED_INSTANCE);
            return ParamBinder.hasBoundConstructor(resourceClass)
                    ? ParamBinder.construct(resourceClass, context) : createResourceInstance(resourceClass);
        }

        JsonbResolvers jsonbResolvers() {
            return providers.jsonb();
        }

        RestProviders providers() {
            return providers;
        }
    }
}
