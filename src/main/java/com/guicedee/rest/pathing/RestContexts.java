// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.pathing;

import com.guicedee.client.IGuiceContext;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.EntityTag;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Variant;
import jakarta.ws.rs.ext.RuntimeDelegate;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * The per-request {@code @Context} types other than {@code UriInfo} and {@code SecurityContext}:
 * {@link Request}, {@link HttpHeaders}, {@link ResourceInfo} and {@link Application}. Each is a thread-bound proxy that
 * answers for whichever REST invocation runs on the calling thread, so it can be injected into resource fields as well
 * as received as a resource method parameter.
 */
final class RestContexts {
    private static final Map<Class<?>, Object> PROXIES = new LinkedHashMap<>();

    static {
        register(Request.class, RequestPreconditions::new);
        register(HttpHeaders.class, RestContexts::headers);
        register(ResourceInfo.class, RestContexts::resourceInfo);
        register(jakarta.ws.rs.container.ResourceContext.class, RestResourceContext::new);
        register(jakarta.ws.rs.sse.Sse.class, context -> ServerSentEvents.FACTORY);
        register(jakarta.ws.rs.sse.SseEventSink.class, ServerSentEvents::sink);
        register(jakarta.ws.rs.ext.Providers.class, context -> OperationRegistry.selectedProviders(context).registry());
        register(jakarta.ws.rs.core.Configuration.class,
                context -> OperationRegistry.selectedProviders(context).registry().configuration());
    }

    /** Contexts that are concrete classes cannot be proxied, so they are resolved when they are injected. */
    private static final Map<Class<?>, Function<RoutingContext, ?>> RESOLVED = Map.of(
            Application.class, RestContexts::application);

    /** Routing context key holding the Vary tokens {@code Request.selectVariant} adds to the response. */
    static final String VARY = RestContexts.class.getName() + ".vary";

    private static final ClassValue<List<Field>> FIELDS = new ClassValue<>() {
        @Override
        protected List<Field> computeValue(Class<?> type) {
            var fields = new ArrayList<Field>();
            for (Class<?> owner = type; owner != null; owner = owner.getSuperclass()) {
                for (var field : owner.getDeclaredFields()) {
                    int modifiers = field.getModifiers();
                    if (!supports(field.getType()) || !field.isAnnotationPresent(Context.class)
                            || Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) continue;
                    if (!field.trySetAccessible()) {
                        throw new IllegalStateException("Open " + owner.getPackageName()
                                + " to com.guicedee.rest to inject @Context " + field.getType().getSimpleName()
                                + " into " + field);
                    }
                    fields.add(field);
                }
            }
            return List.copyOf(fields);
        }
    };

    private RestContexts() {}

    private static <T> void register(Class<T> type, Function<RoutingContext, T> factory) {
        PROXIES.put(type, type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, arguments) -> {
                    if (method.getDeclaringClass() == Object.class) {
                        return switch (method.getName()) {
                            case "equals" -> proxy == arguments[0];
                            case "hashCode" -> System.identityHashCode(proxy);
                            default -> "Current REST request " + type.getSimpleName();
                        };
                    }
                    var context = RestUriInfo.currentContext();
                    if (context == null) {
                        throw new IllegalStateException("No active REST request for @Context " + type.getSimpleName());
                    }
                    try {
                        return method.invoke(factory.apply(context), arguments);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                })));
    }

    /** True when the type is one of the contexts supplied here. */
    static boolean supports(Class<?> type) {
        return PROXIES.containsKey(type) || RESOLVED.containsKey(type);
    }

    /** The value for a {@code @Context} parameter of a supported type. */
    static Object forRequest(Class<?> type, RoutingContext context) {
        var resolver = RESOLVED.get(type);
        return resolver != null ? resolver.apply(context) : PROXIES.get(type);
    }

    static void inject(Object instance) throws IllegalAccessException {
        if (instance == null) return;
        var fields = FIELDS.get(instance.getClass());
        if (fields.isEmpty()) return;
        synchronized (instance) {
            var context = RestUriInfo.currentContext();
            for (var field : fields) {
                var value = RESOLVED.containsKey(field.getType())
                        ? (context == null ? null : forRequest(field.getType(), context))
                        : PROXIES.get(field.getType());
                if (value != null && field.get(instance) != value) field.set(instance, value);
            }
        }
    }

    private static ResourceInfo resourceInfo(RoutingContext context) {
        return new ResourceInfo() {
            @Override
            public Method getResourceMethod() {
                return OperationRegistry.selectedMethod(context);
            }

            @Override
            public Class<?> getResourceClass() {
                return OperationRegistry.selectedResource(context);
            }
        };
    }

    private static Application application(RoutingContext context) {
        Class<?> type = OperationRegistry.selectedApplication(context);
        if (type == null || !Application.class.isAssignableFrom(type)) return new Application();
        return (Application) IGuiceContext.get(type);
    }

    // ------------------------------------------------------------------ HttpHeaders

    private static HttpHeaders headers(RoutingContext context) {
        return new RequestHeaders(context);
    }

    private record RequestHeaders(RoutingContext context) implements HttpHeaders {
        @Override
        public List<String> getRequestHeader(String name) {
            if (name == null) return List.of();
            var values = context.request().headers().getAll(name);
            return values == null ? List.of() : List.copyOf(values);
        }

        @Override
        public String getHeaderString(String name) {
            if (name == null) return null;
            var values = context.request().headers().getAll(name);
            return values == null || values.isEmpty() ? null : String.join(",", values);
        }

        @Override
        public boolean containsHeaderString(String name, String valueSeparatorRegex,
                                            java.util.function.Predicate<String> valuePredicate) {
            if (name == null || valueSeparatorRegex == null || valuePredicate == null) return false;
            for (var value : getRequestHeader(name)) {
                for (var token : value.split(valueSeparatorRegex)) {
                    if (valuePredicate.test(token.trim())) return true;
                }
            }
            return false;
        }

        @Override
        public MultivaluedMap<String, String> getRequestHeaders() {
            var store = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
            for (var entry : context.request().headers()) {
                var values = (ArrayList<String>) null;
                var existing = store.get(entry.getKey());
                if (existing == null) {
                    values = new ArrayList<>();
                    store.put(entry.getKey(), values);
                } else {
                    values = (ArrayList<String>) existing;
                }
                values.add(entry.getValue());
            }
            store.replaceAll((name, values) -> Collections.unmodifiableList(values));
            return new AbstractMultivaluedMap<>(Collections.unmodifiableMap(store)) {};
        }

        @Override
        public List<MediaType> getAcceptableMediaTypes() {
            return acceptableMediaTypes(getHeaderString(ACCEPT));
        }

        @Override
        public List<Locale> getAcceptableLanguages() {
            return acceptableLanguages(getHeaderString(ACCEPT_LANGUAGE));
        }

        @Override
        public MediaType getMediaType() {
            var value = getHeaderString(CONTENT_TYPE);
            return value == null || value.isBlank() ? null : MediaType.valueOf(value);
        }

        @Override
        public Locale getLanguage() {
            var value = getHeaderString(CONTENT_LANGUAGE);
            return value == null || value.isBlank() ? null : Locale.forLanguageTag(value.trim());
        }

        @Override
        public Map<String, Cookie> getCookies() {
            var cookies = new LinkedHashMap<String, Cookie>();
            var header = getHeaderString(COOKIE);
            if (header == null) return Collections.unmodifiableMap(cookies);
            int version = Cookie.DEFAULT_VERSION;
            String name = null;
            String value = null;
            String path = null;
            String domain = null;
            var tokens = new ArrayList<String>();
            for (var line : context.request().headers().getAll(COOKIE)) tokens.addAll(splitCookies(line));
            for (var token : tokens) {
                int equals = token.indexOf('=');
                String key = (equals < 0 ? token : token.substring(0, equals)).trim();
                String text = equals < 0 ? "" : unquote(token.substring(equals + 1).trim());
                if (key.equalsIgnoreCase("$Version")) {
                    try {
                        version = Integer.parseInt(text);
                    } catch (NumberFormatException ignored) {
                        // keep the default version
                    }
                } else if (key.equalsIgnoreCase("$Path")) {
                    path = text;
                } else if (key.equalsIgnoreCase("$Domain")) {
                    domain = text;
                } else {
                    if (name != null) cookies.put(name, cookie(name, value, version, path, domain));
                    name = key;
                    value = text;
                    path = null;
                    domain = null;
                }
            }
            if (name != null) cookies.put(name, cookie(name, value, version, path, domain));
            return Collections.unmodifiableMap(cookies);
        }

        private static Cookie cookie(String name, String value, int version, String path, String domain) {
            var builder = new Cookie.Builder(name).value(value).version(version);
            if (path != null) builder.path(path);
            if (domain != null) builder.domain(domain);
            return builder.build();
        }

        private static List<String> splitCookies(String line) {
            var parts = new ArrayList<String>();
            var current = new StringBuilder();
            boolean quoted = false;
            for (char character : line.toCharArray()) {
                if (character == '"') quoted = !quoted;
                if ((character == ';' || character == ',') && !quoted) {
                    if (!current.toString().isBlank()) parts.add(current.toString().trim());
                    current.setLength(0);
                } else {
                    current.append(character);
                }
            }
            if (!current.toString().isBlank()) parts.add(current.toString().trim());
            return parts;
        }

        private static String unquote(String text) {
            return text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")
                    ? text.substring(1, text.length() - 1) : text;
        }

        @Override
        public Date getDate() {
            var value = getHeaderString(DATE);
            return value == null ? null : parseDate(value);
        }

        @Override
        public int getLength() {
            var value = getHeaderString(CONTENT_LENGTH);
            if (value == null) return -1;
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException failure) {
                return -1;
            }
        }
    }

    static List<MediaType> acceptableMediaTypes(String header) {
        if (header == null || header.isBlank()) return List.of(MediaType.WILDCARD_TYPE);
        var types = new ArrayList<MediaType>();
        for (var part : splitList(header)) {
            try {
                types.add(MediaType.valueOf(part));
            } catch (IllegalArgumentException ignored) {
                // an unparseable range cannot be acceptable
            }
        }
        if (types.isEmpty()) return List.of(MediaType.WILDCARD_TYPE);
        types.sort(Comparator.comparingDouble((MediaType type) -> quality(type.getParameters().get("q"))).reversed());
        return List.copyOf(types);
    }

    static List<Locale> acceptableLanguages(String header) {
        if (header == null || header.isBlank()) return List.of(new Locale("*"));
        record Ranged(Locale locale, double quality) {}
        var ranges = new ArrayList<Ranged>();
        for (var part : splitList(header)) {
            var pieces = part.split(";");
            String tag = pieces[0].trim();
            double q = 1;
            for (int i = 1; i < pieces.length; i++) {
                var parameter = pieces[i].trim();
                if (parameter.regionMatches(true, 0, "q=", 0, 2)) q = quality(parameter.substring(2).trim());
            }
            ranges.add(new Ranged("*".equals(tag) ? new Locale("*") : Locale.forLanguageTag(tag), q));
        }
        ranges.sort(Comparator.comparingDouble(Ranged::quality).reversed());
        return ranges.stream().map(Ranged::locale).toList();
    }

    private static double quality(String value) {
        if (value == null) return 1;
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException failure) {
            return 1;
        }
    }

    private static List<String> splitList(String header) {
        var parts = new ArrayList<String>();
        var current = new StringBuilder();
        boolean quoted = false;
        for (char character : header.toCharArray()) {
            if (character == '"') quoted = !quoted;
            if (character == ',' && !quoted) {
                if (!current.toString().isBlank()) parts.add(current.toString().trim());
                current.setLength(0);
            } else {
                current.append(character);
            }
        }
        if (!current.toString().isBlank()) parts.add(current.toString().trim());
        return parts;
    }

    private static Date parseDate(String value) {
        try {
            return RuntimeDelegate.getInstance().createHeaderDelegate(Date.class).fromString(value);
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    // ------------------------------------------------------------------ Request

    private static final class RequestPreconditions implements Request {
        private final RoutingContext context;

        private RequestPreconditions(RoutingContext context) {
            this.context = context;
        }

        @Override
        public String getMethod() {
            return context.request().method().name();
        }

        @Override
        public Variant selectVariant(List<Variant> variants) {
            if (variants == null || variants.isEmpty()) {
                throw new IllegalArgumentException("variants must not be null or empty");
            }
            var accept = acceptableMediaTypes(header("Accept"));
            var languages = weightedTokens(header("Accept-Language"));
            var encodings = weightedTokens(header("Accept-Encoding"));
            var vary = new java.util.LinkedHashSet<String>();
            for (var variant : variants) {
                if (variant.getMediaType() != null) vary.add("Accept");
                if (variant.getLanguage() != null) vary.add("Accept-Language");
                if (variant.getEncoding() != null) vary.add("Accept-Encoding");
            }
            if (!vary.isEmpty()) context.put(VARY, vary);
            Variant best = null;
            double[] bestScore = null;
            for (var variant : variants) {
                double media = 1;
                if (variant.getMediaType() != null && header("Accept") != null) {
                    media = mediaQuality(variant.getMediaType(), accept);
                    if (media <= 0) continue;
                }
                double language = 1;
                if (variant.getLanguage() != null && languages != null) {
                    language = languageQuality(variant.getLanguage(), languages);
                    if (language <= 0) continue;
                }
                double encoding = 1;
                if (variant.getEncoding() != null && encodings != null) {
                    encoding = encodings.getOrDefault(variant.getEncoding().toLowerCase(Locale.ROOT),
                            encodings.getOrDefault("*", 0d));
                    if (encoding <= 0) continue;
                }
                var score = new double[]{media, language, encoding};
                if (bestScore == null || compare(score, bestScore) > 0) {
                    best = variant;
                    bestScore = score;
                }
            }
            return best;
        }

        private static int compare(double[] left, double[] right) {
            for (int i = 0; i < left.length; i++) {
                int order = Double.compare(left[i], right[i]);
                if (order != 0) return order;
            }
            return 0;
        }

        private static double mediaQuality(MediaType offered, List<MediaType> accepted) {
            double best = 0;
            int specificity = -1;
            for (var range : accepted) {
                if (!offered.isCompatible(range)) continue;
                int rank = range.isWildcardType() ? 0 : range.isWildcardSubtype() ? 1 : 2;
                if (rank > specificity) {
                    specificity = rank;
                    best = quality(range.getParameters().get("q"));
                }
            }
            return best;
        }

        private static double languageQuality(Locale offered, Map<String, Double> ranges) {
            double best = 0;
            int specificity = -1;
            for (var range : ranges.entrySet()) {
                var tag = range.getKey();
                var locale = Locale.forLanguageTag(tag);
                boolean wildcard = tag.equals("*");
                boolean match = wildcard || locale.getLanguage().equalsIgnoreCase(offered.getLanguage())
                        && (locale.getCountry().isEmpty() || locale.getCountry().equalsIgnoreCase(offered.getCountry()));
                if (!match) continue;
                int rank = wildcard ? 0 : locale.getCountry().isEmpty() ? 1 : 2;
                if (rank > specificity) {
                    specificity = rank;
                    best = range.getValue();
                }
            }
            return best;
        }

        private static Map<String, Double> weightedTokens(String header) {
            if (header == null) return null;
            var encodings = new LinkedHashMap<String, Double>();
            for (var part : splitList(header)) {
                var pieces = part.split(";");
                double q = 1;
                for (int i = 1; i < pieces.length; i++) {
                    var parameter = pieces[i].trim();
                    if (parameter.regionMatches(true, 0, "q=", 0, 2)) q = quality(parameter.substring(2).trim());
                }
                encodings.put(pieces[0].trim().toLowerCase(Locale.ROOT), q);
            }
            return encodings;
        }

        private String header(String name) {
            var values = context.request().headers().getAll(name);
            return values == null || values.isEmpty() ? null : String.join(",", values);
        }

        @Override
        public Response.ResponseBuilder evaluatePreconditions(EntityTag eTag) {
            if (eTag == null) throw new IllegalArgumentException("eTag must not be null");
            return evaluate(null, eTag);
        }

        @Override
        public Response.ResponseBuilder evaluatePreconditions(Date lastModified) {
            if (lastModified == null) throw new IllegalArgumentException("lastModified must not be null");
            return evaluate(lastModified, null);
        }

        @Override
        public Response.ResponseBuilder evaluatePreconditions(Date lastModified, EntityTag eTag) {
            if (lastModified == null || eTag == null) {
                throw new IllegalArgumentException("lastModified and eTag must not be null");
            }
            return evaluate(lastModified, eTag);
        }

        @Override
        public Response.ResponseBuilder evaluatePreconditions() {
            return header("If-Match") != null ? Response.status(Response.Status.PRECONDITION_FAILED) : null;
        }

        private Response.ResponseBuilder evaluate(Date lastModified, EntityTag eTag) {
            String ifMatch = header("If-Match");
            String ifNoneMatch = header("If-None-Match");
            boolean safe = getMethod().equals("GET") || getMethod().equals("HEAD");

            Response.ResponseBuilder failure = null;
            if (ifMatch != null) {
                if (eTag != null && !matches(ifMatch, eTag, true)) failure = precondition(eTag, lastModified);
            } else if (lastModified != null && header("If-Unmodified-Since") != null) {
                var since = parseDate(header("If-Unmodified-Since"));
                if (since != null && seconds(lastModified) > seconds(since)) failure = precondition(eTag, lastModified);
            }
            if (failure != null) return failure;

            if (ifNoneMatch != null) {
                if (eTag != null && matches(ifNoneMatch, eTag, false)) {
                    return safe ? notModified(eTag, lastModified) : precondition(eTag, lastModified);
                }
            } else if (lastModified != null && safe && header("If-Modified-Since") != null) {
                var since = parseDate(header("If-Modified-Since"));
                if (since != null && seconds(lastModified) <= seconds(since)) return notModified(eTag, lastModified);
            }
            return null;
        }

        private static long seconds(Date date) {
            return date.getTime() / 1000;
        }

        private static boolean matches(String header, EntityTag current, boolean strong) {
            for (var part : splitList(header)) {
                if (part.equals("*")) return true;
                EntityTag candidate;
                try {
                    candidate = EntityTag.valueOf(part);
                } catch (IllegalArgumentException invalid) {
                    continue;
                }
                if (candidate.getValue().equals(current.getValue())
                        && (!strong || !candidate.isWeak() && !current.isWeak())) {
                    return true;
                }
            }
            return false;
        }

        private static Response.ResponseBuilder precondition(EntityTag eTag, Date lastModified) {
            return Response.status(Response.Status.PRECONDITION_FAILED);
        }

        private static Response.ResponseBuilder notModified(EntityTag eTag, Date lastModified) {
            var builder = Response.notModified();
            if (eTag != null) builder.tag(eTag);
            if (lastModified != null) builder.lastModified(lastModified);
            return builder;
        }
    }
}
