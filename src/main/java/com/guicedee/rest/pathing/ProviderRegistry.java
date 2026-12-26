// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.google.inject.TypeLiteral;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.utils.Discovery;
import jakarta.annotation.Priority;
import jakarta.ws.rs.ConstrainedTo;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.RuntimeType;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Configuration;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.ext.ContextResolver;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.Produces;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Every provider of one REST application, resolved once when the application is registered.
 *
 * <p>Nothing here is computed per request: the filters and interceptors that apply to a resource method are selected
 * (name binding and dynamic features included) into arrays when the route is registered, and the entity provider chosen
 * for a type and media type is cached after its first use. A request therefore pays an array walk for its filters and
 * one map lookup for each entity it reads or writes. Providers are created through Guice, never through CDI.</p>
 */
final class ProviderRegistry implements Providers {
    private static final Object NONE = new Object();
    private static final Entry[] NO_ENTRIES = new Entry[0];
    private static final Annotation[] NO_ANNOTATIONS = new Annotation[0];
    /** Stands for every type or subtype of a family that no provider names. */
    private static final String UNMATCHED = "$unmatched$";
    /** A hard bound on the reader and writer candidate lists each registry keeps. */
    private static final int MAX_CACHED_LISTS = 2048;

    private final Map<Class<?>, Object> registrations;
    private final Map<String, Object> properties;
    private final List<Entry> readers = new ArrayList<>();
    private final List<Entry> writers = new ArrayList<>();
    private final List<Entry> readerInterceptors = new ArrayList<>();
    private final List<Entry> writerInterceptors = new ArrayList<>();
    private final List<Entry> requestFilters = new ArrayList<>();
    private final List<Entry> responseFilters = new ArrayList<>();
    private final List<Entry> converters = new ArrayList<>();
    private final List<Entry> resolvers = new ArrayList<>();
    private final List<Entry> dynamicFeatures = new ArrayList<>();
    private final Set<Class<?>> enabledFeatures = new LinkedHashSet<>();
    private final ExceptionMappers exceptions;
    private final RouteChain global;
    private final Entry[] preMatching;
    private final Map<Class<?>, Integer> priorities = new LinkedHashMap<>();
    private final boolean userReaders;
    private final boolean userWriters;

    private final Map<LookupKey, Object[]> readerCache = new ConcurrentHashMap<>();
    private final Map<LookupKey, Object[]> writerCache = new ConcurrentHashMap<>();
    private volatile MediaIndex readerMedia;
    private volatile MediaIndex writerMedia;
    private final Map<Key, Object> converterCache = new ConcurrentHashMap<>();
    private final Map<List<Class<?>>, Object> locatedMatchers = new ConcurrentHashMap<>();
    private final Map<ChainKey, RouteChain> chains = new ConcurrentHashMap<>();
    private final RuntimeConfiguration configuration;

    ProviderRegistry(Map<Class<?>, Object> registered, Map<String, Object> properties, Map<Class<?>, Integer> priorities) {
        this.registrations = new LinkedHashMap<>(registered);
        this.properties = new LinkedHashMap<>(properties);
        this.priorities.putAll(priorities);
        applyFeatures();
        for (var registration : registrations.entrySet()) classify(registration.getKey(), registration.getValue());
        readers.sort(ORDER);
        writers.sort(ORDER);
        this.exceptions = new ExceptionMappers(registrations, this::instantiate);
        userReaders = !readers.isEmpty();
        userWriters = !writers.isEmpty();
        configuration = new RuntimeConfiguration(this.registrations, this.properties, enabledFeatures, this.priorities);
        preMatching = requestFilters.stream().filter(entry -> entry.preMatching).sorted(ORDER).toArray(Entry[]::new);
        global = computeChain(null, null, null);
    }

    boolean isEmpty() {
        return registrations.isEmpty();
    }

    ExceptionMappers exceptions() {
        return exceptions;
    }

    /** Every registered class with its instance, or null when the provider is created on first use. */
    Map<Class<?>, Object> registrations() {
        return java.util.Collections.unmodifiableMap(registrations);
    }

    boolean hasResponseFilters() {
        return !responseFilters.isEmpty() || !dynamicFeatures.isEmpty();
    }

    Configuration configuration() {
        return configuration;
    }

    boolean hasEntityProviders() {
        return userReaders || userWriters;
    }

    boolean hasUserReaders() {
        return userReaders;
    }

    boolean hasUserWriters() {
        return userWriters;
    }

    boolean hasPreMatching() {
        return preMatching.length > 0;
    }

    Entry[] preMatching() {
        return preMatching;
    }

    RouteChain globalChain() {
        return global;
    }

    // Registration

    private int priority(Class<?> type) {
        var override = priorities.get(type);
        if (override != null) return override;
        var priority = type.getAnnotation(Priority.class);
        return priority == null ? Priorities.USER : priority.value();
    }

    private void applyFeatures() {
        var done = new LinkedHashSet<Class<?>>();
        boolean progress = true;
        while (progress) {
            progress = false;
            for (var registration : List.copyOf(registrations.entrySet())) {
                var type = registration.getKey();
                if (!jakarta.ws.rs.core.Feature.class.isAssignableFrom(type) || !Discovery.isConcrete(type)
                        || constrainedToClient(type) || !done.add(type)) continue;
                progress = true;
                var feature = (jakarta.ws.rs.core.Feature) (registration.getValue() == null
                        ? IGuiceContext.get(type) : registration.getValue());
                var context = new RuntimeConfiguration(registrations, properties, enabledFeatures, priorities);
                if (feature.configure(context)) enabledFeatures.add(type);
            }
        }
    }

    private static boolean constrainedToClient(Class<?> type) {
        var constrained = type.getAnnotation(ConstrainedTo.class);
        return constrained != null && constrained.value() == RuntimeType.CLIENT;
    }

    private void classify(Class<?> type, Object instance) {
        if (!Discovery.isConcrete(type) || constrainedToClient(type)) return;
        if (MessageBodyReader.class.isAssignableFrom(type)) {
            readers.add(new Entry(type, instance, priority(type), names(type), media(type, true), handled(type, MessageBodyReader.class)));
        }
        if (MessageBodyWriter.class.isAssignableFrom(type)) {
            writers.add(new Entry(type, instance, priority(type), names(type), media(type, false), handled(type, MessageBodyWriter.class)));
        }
        if (ReaderInterceptor.class.isAssignableFrom(type)) {
            readerInterceptors.add(new Entry(type, instance, priority(type), names(type), null, Object.class));
        }
        if (WriterInterceptor.class.isAssignableFrom(type)) {
            writerInterceptors.add(new Entry(type, instance, priority(type), names(type), null, Object.class));
        }
        if (ContainerRequestFilter.class.isAssignableFrom(type)) {
            var entry = new Entry(type, instance, priority(type), names(type), null, Object.class);
            entry.preMatching = type.isAnnotationPresent(PreMatching.class);
            requestFilters.add(entry);
        }
        if (ContainerResponseFilter.class.isAssignableFrom(type)) {
            responseFilters.add(new Entry(type, instance, priority(type), names(type), null, Object.class));
        }
        if (ParamConverterProvider.class.isAssignableFrom(type)) {
            converters.add(new Entry(type, instance, priority(type), names(type), null, Object.class));
        }
        if (ContextResolver.class.isAssignableFrom(type)) {
            resolvers.add(new Entry(type, instance, priority(type), names(type), media(type, false), handled(type, ContextResolver.class)));
        }
        if (DynamicFeature.class.isAssignableFrom(type)) {
            dynamicFeatures.add(new Entry(type, instance, priority(type), names(type), null, Object.class));
        }
    }

    private static Set<Class<? extends Annotation>> names(AnnotatedElement element) {
        var names = new LinkedHashSet<Class<? extends Annotation>>();
        for (var annotation : element.getAnnotations()) {
            if (annotation.annotationType().isAnnotationPresent(NameBinding.class)) names.add(annotation.annotationType());
        }
        return names;
    }

    private static MediaType[] media(Class<?> type, boolean consumes) {
        String[] values = consumes
                ? (type.isAnnotationPresent(jakarta.ws.rs.Consumes.class) ? type.getAnnotation(jakarta.ws.rs.Consumes.class).value() : new String[0])
                : (type.isAnnotationPresent(Produces.class) ? type.getAnnotation(Produces.class).value() : new String[0]);
        var media = new ArrayList<MediaType>();
        for (String value : values) {
            for (String part : value.split(",")) if (!part.isBlank()) media.add(MediaType.valueOf(part.trim()));
        }
        return media.isEmpty() ? new MediaType[]{MediaType.WILDCARD_TYPE} : media.toArray(MediaType[]::new);
    }

    private static Class<?> handled(Class<?> type, Class<?> contract) {
        try {
            var supertype = TypeLiteral.get(type).getSupertype(contract).getType();
            if (supertype instanceof ParameterizedType parameterized) {
                var argument = parameterized.getActualTypeArguments()[0];
                if (argument instanceof Class<?> raw) return raw;
                if (argument instanceof ParameterizedType generic && generic.getRawType() instanceof Class<?> raw) return raw;
                if (argument instanceof java.lang.reflect.GenericArrayType) return Object[].class;
            }
        } catch (RuntimeException unresolved) {
            // an unresolvable type argument serves every type
        }
        return Object.class;
    }

    // Provider entries

    /** A registered provider, instantiated on first use. */
    final class Entry {
        final Class<?> type;
        final int priority;
        final Set<Class<? extends Annotation>> names;
        final MediaType[] media;
        final Class<?> handled;
        boolean preMatching;
        private volatile Object instance;

        Entry(Class<?> type, Object instance, int priority, Set<Class<? extends Annotation>> names, MediaType[] media,
              Class<?> handled) {
            this.type = type;
            this.instance = instance;
            this.priority = priority;
            this.names = names;
            this.media = media;
            this.handled = handled;
        }

        Object get() {
            Object current = instance;
            if (current == null) {
                synchronized (this) {
                    current = instance;
                    if (current == null) {
                        current = instantiate(type);
                        instance = current;
                    }
                }
            }
            return current;
        }

        @SuppressWarnings("unchecked")
        <T> T as() {
            return (T) get();
        }
    }

    private static final Comparator<Entry> ORDER = Comparator.comparingInt((Entry entry) -> entry.priority);

    static final ProviderRegistry EMPTY = new ProviderRegistry(Map.of(), Map.of(), Map.of());

    // Instantiation

    private volatile jakarta.ws.rs.core.Application application;

    /** Records the application the providers belong to, for the providers that inject it. */
    void bind(jakarta.ws.rs.core.Application application) {
        this.application = application;
    }

    /**
     * Creates a provider. A provider whose public constructor takes only {@code @Context} values is built through the
     * constructor with the most such parameters, as the specification requires; any other provider is built through
     * Guice. Context proxies resolve the request they are used in, so one instance serves every request.
     */
    Object instantiate(Class<?> type) {
        try {
            java.lang.reflect.Constructor<?> chosen = null;
            for (var constructor : type.getConstructors()) {
                if (constructor.getParameterCount() == 0 || !contextOnly(constructor)
                        || java.util.Arrays.stream(constructor.getAnnotations())
                        .anyMatch(annotation -> annotation.annotationType().getSimpleName().equals("Inject"))) continue;
                if (chosen == null || constructor.getParameterCount() > chosen.getParameterCount()) chosen = constructor;
            }
            Object instance;
            if (chosen != null) {
                var parameters = chosen.getParameters();
                var arguments = new Object[parameters.length];
                for (int i = 0; i < arguments.length; i++) arguments[i] = contextValue(parameters[i].getType());
                instance = chosen.newInstance(arguments);
            } else {
                try {
                    instance = IGuiceContext.get(type);
                } catch (com.google.inject.ConfigurationException | com.google.inject.ProvisionException failure) {
                    var constructor = type.getDeclaredConstructor();
                    constructor.setAccessible(true);
                    instance = constructor.newInstance();
                }
            }
            inject(instance);
            return instance;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot create the provider " + type.getName(), failure);
        }
    }

    /** Injects the {@code @Context} fields of a provider or application component. */
    void inject(Object instance) throws IllegalAccessException {
        RestUriInfo.inject(instance);
        var current = application;
        if (current == null) return;
        for (Class<?> owner = instance.getClass(); owner != null; owner = owner.getSuperclass()) {
            for (var field : owner.getDeclaredFields()) {
                if (field.getType() == jakarta.ws.rs.core.Application.class
                        && field.isAnnotationPresent(jakarta.ws.rs.core.Context.class)
                        && !java.lang.reflect.Modifier.isStatic(field.getModifiers())
                        && field.trySetAccessible()) {
                    field.set(instance, current);
                }
            }
        }
    }

    private static boolean contextOnly(java.lang.reflect.Constructor<?> constructor) {
        for (var parameter : constructor.getParameters()) {
            if (!parameter.isAnnotationPresent(jakarta.ws.rs.core.Context.class)) return false;
        }
        return true;
    }

    private Object contextValue(Class<?> type) {
        if (type == jakarta.ws.rs.core.Application.class) return application;
        if (type == Providers.class) return this;
        if (type == Configuration.class) return configuration;
        if (type == jakarta.ws.rs.core.UriInfo.class) return RestUriInfo.proxy();
        if (type == jakarta.ws.rs.core.SecurityContext.class) return RestSecurityContext.proxy();
        return RestContexts.forRequest(type, null);
    }

    // Chains

    /** The filters and interceptors of one resource method, in the order they run. */
    record RouteChain(Entry[] requestFilters, Entry[] responseFilters, Entry[] readerInterceptors,
                      Entry[] writerInterceptors) {
        static final RouteChain NONE = new RouteChain(NO_ENTRIES, NO_ENTRIES, NO_ENTRIES, NO_ENTRIES);

        boolean plain() {
            return readerInterceptors.length == 0 && writerInterceptors.length == 0;
        }
    }

    private record ChainKey(Class<?> resource, Method method) {}

    /** The chain of a resource method, computed once per method. */
    RouteChain chain(Class<?> resource, Class<?> application, Method method) {
        if (registrations.isEmpty()) return RouteChain.NONE;
        return chains.computeIfAbsent(new ChainKey(resource, method), key -> computeChain(resource, application, method));
    }

    private RouteChain computeChain(Class<?> resource, Class<?> application, Method method) {
        var bound = new LinkedHashSet<Class<? extends Annotation>>();
        if (application != null) bound.addAll(names(application));
        if (resource != null) bound.addAll(names(resource));
        if (method != null) bound.addAll(names(method));
        var request = select(requestFilters, bound, false);
        var response = select(responseFilters, bound, true);
        var reading = select(readerInterceptors, bound, false);
        var writing = select(writerInterceptors, bound, false);
        if (method != null && !dynamicFeatures.isEmpty()) {
            var info = new ResourceInfo() {
                @Override public Method getResourceMethod() { return method; }
                @Override public Class<?> getResourceClass() { return resource; }
            };
            var extras = new LinkedHashMap<Class<?>, Object>();
            var extraPriorities = new LinkedHashMap<Class<?>, Integer>();
            for (var entry : dynamicFeatures) {
                var context = new RuntimeConfiguration(extras, properties, enabledFeatures, extraPriorities);
                ((DynamicFeature) entry.get()).configure(info, context);
            }
            if (!extras.isEmpty()) {
                var requests = new ArrayList<>(Arrays.asList(request));
                var responses = new ArrayList<>(Arrays.asList(response));
                var readersAdded = new ArrayList<>(Arrays.asList(reading));
                var writersAdded = new ArrayList<>(Arrays.asList(writing));
                extras.forEach((type, instance) -> {
                    int priority = extraPriorities.getOrDefault(type, priority(type));
                    if (ContainerRequestFilter.class.isAssignableFrom(type)) {
                        requests.add(new Entry(type, instance, priority, Set.of(), null, Object.class));
                    }
                    if (ContainerResponseFilter.class.isAssignableFrom(type)) {
                        responses.add(new Entry(type, instance, priority, Set.of(), null, Object.class));
                    }
                    if (ReaderInterceptor.class.isAssignableFrom(type)) {
                        readersAdded.add(new Entry(type, instance, priority, Set.of(), null, Object.class));
                    }
                    if (WriterInterceptor.class.isAssignableFrom(type)) {
                        writersAdded.add(new Entry(type, instance, priority, Set.of(), null, Object.class));
                    }
                });
                requests.sort(ORDER);
                responses.sort(ORDER.reversed());
                readersAdded.sort(ORDER);
                writersAdded.sort(ORDER);
                request = requests.toArray(Entry[]::new);
                response = responses.toArray(Entry[]::new);
                reading = readersAdded.toArray(Entry[]::new);
                writing = writersAdded.toArray(Entry[]::new);
            }
        }
        if (request.length == 0 && response.length == 0 && reading.length == 0 && writing.length == 0) return RouteChain.NONE;
        return new RouteChain(request, response, reading, writing);
    }

    private static Entry[] select(List<Entry> candidates, Set<Class<? extends Annotation>> bound, boolean descending) {
        var selected = new ArrayList<Entry>();
        for (var entry : candidates) {
            if (entry.preMatching) continue;
            if (bound.containsAll(entry.names)) selected.add(entry);
        }
        selected.sort(descending ? ORDER.reversed() : ORDER);
        return selected.isEmpty() ? NO_ENTRIES : selected.toArray(Entry[]::new);
    }

    // Entity providers

    private record Key(Class<?> type, Type generic, MediaType media) {}

    private record LookupKey(Class<?> type, MediaType media) {}

    /** The route matcher of a class a sub-resource locator returned, built once per class and application. */
    Object located(Class<?> type, Class<?> applicationClass, java.util.function.Supplier<Object> factory) {
        var key = java.util.Arrays.asList(type, applicationClass == null ? Void.class : applicationClass);
        var found = locatedMatchers.get(key);
        return found != null ? found : locatedMatchers.computeIfAbsent(key, ignored -> {
            RestDiagnostics.LOCATED_MATCHERS.incrementAndGet();
            return factory.get();
        });
    }


    private static int score(Entry entry, MediaType wanted) {
        int best = Integer.MAX_VALUE;
        for (var candidate : entry.media) {
            if (!candidate.isCompatible(wanted)) continue;
            int value = candidate.isWildcardType() ? 2 : candidate.isWildcardSubtype() ? 1 : 0;
            if (candidate.getType().equalsIgnoreCase(wanted.getType()) && candidate.getSubtype().equalsIgnoreCase(wanted.getSubtype())) value = 0;
            best = Math.min(best, value);
        }
        return best;
    }

    private static int distance(Class<?> concrete, Class<?> handled) {
        if (handled == Object.class) return 1000;
        if (!handled.isAssignableFrom(concrete)) return Integer.MAX_VALUE;
        int steps = 0;
        for (Class<?> current = concrete; current != null; current = current.getSuperclass(), steps++) {
            if (current == handled) return steps;
        }
        return 500;
    }

    /** The providers that could serve the type and media type, best first. Which one serves is decided per call. */
    private Object[] candidates(List<Entry> entries, List<StandardProviders.Standard> standard, Class<?> type,
                                MediaType media) {
        var wanted = media == null ? MediaType.WILDCARD_TYPE : media;
        var matching = new ArrayList<Entry>();
        for (var entry : entries) {
            if (score(entry, wanted) != Integer.MAX_VALUE && distance(type, entry.handled) != Integer.MAX_VALUE) matching.add(entry);
        }
        // the nearest generic type first, then the nearest media type, then the lowest priority
        matching.sort(Comparator.comparingInt((Entry entry) -> distance(type, entry.handled))
                .thenComparingInt(entry -> score(entry, wanted))
                .thenComparingInt(entry -> entry.priority));
        var ordered = new ArrayList<Object>();
        for (var entry : matching) ordered.add(entry);
        for (var provider : standard) {
            boolean mediaMatches = false;
            for (var candidate : provider.media()) if (candidate.isCompatible(wanted)) mediaMatches = true;
            if (mediaMatches && distance(type, provider.handled()) != Integer.MAX_VALUE) ordered.add(provider.provider());
        }
        return ordered.toArray();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean accepts(Object provider, Class<?> type, Type generic, Annotation[] annotations, MediaType media,
                                   boolean reader) {
        return reader ? ((MessageBodyReader) provider).isReadable(type, generic, annotations, media)
                : ((MessageBodyWriter) provider).isWriteable(type, generic, annotations, media);
    }

    /** The reader for an entity of the type and media type, or null when only the built-in JSON handling applies. */
    @SuppressWarnings("unchecked")
    MessageBodyReader<Object> reader(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
        return (MessageBodyReader<Object>) lookup(readerCache, readers, StandardProviders.READERS, type, generic, annotations, media, true);
    }

    /** The writer for an entity of the type and media type, or null when only the built-in JSON handling applies. */
    @SuppressWarnings("unchecked")
    MessageBodyWriter<Object> writer(Class<?> type, Type generic, Annotation[] annotations, MediaType media) {
        return (MessageBodyWriter<Object>) lookup(writerCache, writers, StandardProviders.WRITERS, type, generic, annotations, media, false);
    }

    private Object lookup(Map<LookupKey, Object[]> cache, List<Entry> entries, List<StandardProviders.Standard> standard,
                          Class<?> type, Type generic, Annotation[] annotations, MediaType media, boolean reader) {
        // the candidates depend on the media type and subtype only, so a client that varies the parameters of its
        // Content-Type (charset, boundary, anything else) cannot grow the cache
        var essence = media == null || media.getParameters().isEmpty() ? media : new MediaType(media.getType(), media.getSubtype());
        var key = new LookupKey(type, essence);
        Object[] found = cache.get(key); // the common case: a media type some provider names, a single hash lookup
        if (found == null) {
            found = unseen(cache, entries, standard, type, essence, key, reader);
        }
        var wanted = media == null ? MediaType.WILDCARD_TYPE : media;
        var supplied = annotations == null ? NO_ANNOTATIONS : annotations;
        var handled = generic == null ? type : generic;
        for (Object candidate : found) {
            Object provider = candidate instanceof Entry entry ? entry.get() : candidate;
            if (accepts(provider, type, handled, supplied, wanted, reader)) return provider;
        }
        return null;
    }

    /**
     * The candidate list for a media type that is not cached under its own name. A media type no provider names
     * (a client can send any Content-Type or Accept) is matched by the wildcards alone, so every such type of a
     * family shares one entry, and the cache holds no more entries than the registered providers can tell apart.
     */
    private Object[] unseen(Map<LookupKey, Object[]> cache, List<Entry> entries, List<StandardProviders.Standard> standard,
                            Class<?> type, MediaType essence, LookupKey key, boolean reader) {
        var canonical = essence == null ? null : canonical(essence, mediaIndex(entries, standard, reader));
        var shared = canonical == essence ? key : new LookupKey(type, canonical);
        Object[] found = shared == key ? null : cache.get(shared);
        if (found == null) {
            found = candidates(entries, standard, type, canonical);
            RestDiagnostics.CANDIDATE_LISTS.incrementAndGet();
            if (cache.size() < MAX_CACHED_LISTS) cache.put(shared, found); // a hard stop, however many providers there are
        }
        return found;
    }

    private MediaIndex mediaIndex(List<Entry> entries, List<StandardProviders.Standard> standard, boolean reader) {
        var index = reader ? readerMedia : writerMedia;
        if (index == null) {
            index = new MediaIndex(entries, standard);
            if (reader) readerMedia = index; else writerMedia = index;
        }
        return index;
    }

    /** The media type, or the media type of its family that selects the same providers. */
    private static MediaType canonical(MediaType media, MediaIndex index) {
        var family = index.families.get(media.getType());
        if (family == null) {
            if ("*".equals(media.getType())) family = index.wildcard; // */* is never replaced, */x if no provider names it
            else return "*".equals(media.getSubtype()) ? index.unknownRange : index.unknown;
        }
        var subtype = media.getSubtype();
        return "*".equals(subtype) || family.subtypes.contains(subtype) ? media : family.unmatched;
    }

    /** The media types the readers or writers declare, to tell a type a provider names from one it cannot. */
    private static final class MediaIndex {
        /** The subtypes some provider names for a type, with the stand-in for any other subtype of that type. */
        record Family(Set<String> subtypes, MediaType unmatched) {
            Family(String type) {
                this(new TreeSet<>(String.CASE_INSENSITIVE_ORDER), new MediaType(type, UNMATCHED));
            }
        }

        final Map<String, Family> families = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Family wildcard = new Family("*"); // stands in when no provider names a wildcard type
        final MediaType unknown = new MediaType(UNMATCHED, UNMATCHED);
        final MediaType unknownRange = new MediaType(UNMATCHED, "*");

        MediaIndex(List<Entry> entries, List<StandardProviders.Standard> standard) {
            for (var entry : entries) add(entry.media);
            for (var provider : standard) add(provider.media());
        }

        private void add(MediaType[] media) {
            for (var declared : media) {
                families.computeIfAbsent(declared.getType(), Family::new).subtypes().add(declared.getSubtype());
            }
        }
    }

    /** The concrete media type an application writer declares for the entity, if one accepts it. */
    MediaType producedType(Object entity, Type generic, List<MediaType> accepted) {
        var type = entity.getClass();
        for (var entry : writers) { // sorted once in the constructor
            if (distance(type, entry.handled) == Integer.MAX_VALUE) continue;
            for (var candidate : entry.media) {
                if (candidate.isWildcardType() || candidate.isWildcardSubtype()) continue;
                if (!accepted.isEmpty() && accepted.stream().noneMatch(range -> range.isCompatible(candidate))) continue;
                if (accepts(entry.get(), type, generic, new Annotation[0], candidate, false)) return candidate;
            }
        }
        return null;
    }

    // ParamConverterProvider

    boolean hasConverters() {
        return !converters.isEmpty();
    }

    @SuppressWarnings("unchecked")
    <T> ParamConverter<T> converter(Class<T> raw, Type generic, Annotation[] annotations) {
        if (converters.isEmpty()) return null;
        boolean cacheable = annotations == null || annotations.length == 0;
        Key key = cacheable ? new Key(raw, generic == null ? raw : generic, null) : null;
        if (key != null) {
            Object cached = converterCache.get(key);
            if (cached != null) return cached == NONE ? null : (ParamConverter<T>) cached;
        }
        ParamConverter<T> found = null;
        for (var entry : converters.stream().sorted(ORDER).toList()) {
            found = ((ParamConverterProvider) entry.get()).getConverter(raw, generic == null ? raw : generic,
                    annotations == null ? new Annotation[0] : annotations);
            if (found != null) break;
        }
        if (key != null) converterCache.put(key, found == null ? NONE : found);
        return found;
    }

    // Providers

    @Override
    public <T> MessageBodyReader<T> getMessageBodyReader(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        @SuppressWarnings("unchecked")
        var reader = (MessageBodyReader<T>) reader(type, genericType, annotations, mediaType);
        return reader;
    }

    @Override
    public <T> MessageBodyWriter<T> getMessageBodyWriter(Class<T> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        @SuppressWarnings("unchecked")
        var writer = (MessageBodyWriter<T>) writer(type, genericType, annotations, mediaType);
        return writer;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T extends Throwable> ExceptionMapper<T> getExceptionMapper(Class<T> type) {
        var mapper = exceptions.find(type);
        return mapper == null ? null : (ExceptionMapper<T>) mapper.mapper();
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> ContextResolver<T> getContextResolver(Class<T> contextType, MediaType mediaType) {
        var wanted = mediaType == null ? MediaType.WILDCARD_TYPE : mediaType;
        return resolvers.stream().filter(entry -> entry.handled == contextType && score(entry, wanted) != Integer.MAX_VALUE)
                .min(Comparator.comparingInt((Entry entry) -> score(entry, wanted)).thenComparingInt(entry -> entry.priority))
                .map(entry -> (ContextResolver<T>) entry.get()).orElse(null);
    }

    /** Applies registrations made through a feature or dynamic feature context. */
    private static final class RuntimeConfiguration implements FeatureContext, Configuration {
        private final Map<Class<?>, Object> registrations;
        private final Map<String, Object> properties;
        private final Set<Class<?>> features;
        private final Map<Class<?>, Integer> priorities;

        RuntimeConfiguration(Map<Class<?>, Object> registrations, Map<String, Object> properties,
                             Set<Class<?>> features, Map<Class<?>, Integer> priorities) {
            this.registrations = registrations;
            this.properties = properties;
            this.features = features;
            this.priorities = priorities;
        }

        @Override public Configuration getConfiguration() { return this; }
        @Override public RuntimeType getRuntimeType() { return RuntimeType.SERVER; }
        @Override public Map<String, Object> getProperties() { return Map.copyOf(properties); }
        @Override public Object getProperty(String name) { return properties.get(name); }
        @Override public java.util.Collection<String> getPropertyNames() { return List.copyOf(properties.keySet()); }
        @Override public boolean isEnabled(jakarta.ws.rs.core.Feature feature) { return features.contains(feature.getClass()); }
        @Override public boolean isEnabled(Class<? extends jakarta.ws.rs.core.Feature> feature) { return features.contains(feature); }
        @Override public boolean isRegistered(Object component) { return component != null && registrations.get(component.getClass()) == component; }
        @Override public boolean isRegistered(Class<?> component) { return registrations.containsKey(component); }

        @Override
        public Map<Class<?>, Integer> getContracts(Class<?> component) {
            var contracts = new LinkedHashMap<Class<?>, Integer>();
            if (!registrations.containsKey(component)) return contracts;
            int priority = priorities.getOrDefault(component, Priorities.USER);
            for (var contract : new Class<?>[]{MessageBodyReader.class, MessageBodyWriter.class, ReaderInterceptor.class,
                    WriterInterceptor.class, ContainerRequestFilter.class, ContainerResponseFilter.class,
                    ExceptionMapper.class, ContextResolver.class, ParamConverterProvider.class,
                    jakarta.ws.rs.core.Feature.class, DynamicFeature.class}) {
                if (contract.isAssignableFrom(component)) contracts.put(contract, priority);
            }
            return contracts;
        }

        @Override public Set<Class<?>> getClasses() { return Set.copyOf(registrations.keySet()); }

        @Override
        public Set<Object> getInstances() {
            var instances = new LinkedHashSet<Object>();
            registrations.values().forEach(value -> { if (value != null) instances.add(value); });
            return instances;
        }

        @Override public FeatureContext property(String name, Object value) {
            if (value == null) properties.remove(name);
            else properties.put(name, value);
            return this;
        }

        @Override public FeatureContext register(Class<?> component) { registrations.putIfAbsent(component, null); return this; }
        @Override public FeatureContext register(Class<?> component, int priority) { priorities.put(component, priority); return register(component); }
        @Override public FeatureContext register(Class<?> component, Class<?>... contracts) { return register(component); }
        @Override public FeatureContext register(Class<?> component, Map<Class<?>, Integer> contracts) { return register(component); }
        @Override public FeatureContext register(Object component) { registrations.putIfAbsent(component.getClass(), component); return this; }
        @Override public FeatureContext register(Object component, int priority) { priorities.put(component.getClass(), priority); return register(component); }
        @Override public FeatureContext register(Object component, Class<?>... contracts) { return register(component); }
        @Override public FeatureContext register(Object component, Map<Class<?>, Integer> contracts) { return register(component); }
    }
}
