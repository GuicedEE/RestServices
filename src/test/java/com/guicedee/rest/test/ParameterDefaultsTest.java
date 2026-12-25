// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.pathing.ParameterExtractor;
import com.guicedee.rest.pathing.ParameterExtractor.ParameterInfo;
import io.vertx.core.MultiMap;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.Cookie;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RequestBody;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;

import static com.guicedee.rest.pathing.ParameterExtractor.ParameterType.*;
import static org.junit.jupiter.api.Assertions.*;

public class ParameterDefaultsTest {
    enum Mode {
        ACTIVE
    }

    public void enumAndMatrix(@QueryParam("mode") Mode mode, @MatrixParam("size") int size) {}

    public void primitives(
            @QueryParam("b") boolean b,
            @QueryParam("c") char c,
            @QueryParam("y") byte y,
            @QueryParam("s") short s,
            @QueryParam("i") int i,
            @QueryParam("l") long l,
            @QueryParam("f") float f,
            @QueryParam("d") double d) {}

    public void nullable(@QueryParam("b") Boolean b, @QueryParam("i") Integer i) {}

    public void defaults(
            @QueryParam("b") @DefaultValue("true") boolean b, @QueryParam("i") @DefaultValue("17") int i) {}

    public void sources(
            @PathParam("absent") int path,
            @HeaderParam("absent") int header,
            @CookieParam("absent") int cookie,
            @FormParam("absent") int form,
            @MatrixParam("absent") int matrix) {}

    public void collections(
            @QueryParam("i") Integer first,
            @QueryParam("i") List<Integer> repeated,
            @QueryParam("i") Set<Integer> unique,
            @QueryParam("i") SortedSet<Integer> sorted,
            @QueryParam("text") @DefaultValue("fallback") List<String> text) {}

    public void requestSources(@PathParam("id") int id,
                               @HeaderParam("X-Count") short count,
                               @CookieParam("visits") long visits,
                               @FormParam("active") boolean active,
                               @MatrixParam("size") int size,
                               @BeanParam Object bean) {}

    public void payload(byte[] bytes) {}

    public void factories(@QueryParam("value") ByValueOf valueOf,
                          @QueryParam("value") ByFromString fromString,
                          @QueryParam("value") ByConstructor constructor) {}

    public void unsupportedType(@QueryParam("value") Object unsupported) {}

    public void wildcardCollection(@QueryParam("value") List<? extends Number> unsupported) {}

    public record ByValueOf(String value) {
        public static ByValueOf valueOf(String input) {
            return new ByValueOf("valueOf:" + input);
        }
    }

    public record ByFromString(String value) {
        public static ByFromString valueOf(String input) {
            throw new IllegalArgumentException(input);
        }

        public static ByFromString fromString(String input) {
            return new ByFromString("fromString:" + input);
        }
    }

    public record ByConstructor(String value) {
        public static ByConstructor fromString(String input) {
            throw new IllegalArgumentException(input);
        }
    }

    private Object[] extract(String name, Map<String, String> values) {
        MultiMap query = MultiMap.caseInsensitiveMultiMap();
        values.forEach(query::add);
        return extract(name, query);
    }

    private Object[] extract(String name, MultiMap values) {
        return extract(name, values, "/resource");
    }

    private Object[] extract(String name, MultiMap values, String path) {
        HttpServerRequest request = proxy(HttpServerRequest.class,
                (proxy, method, args) -> switch (method.getName()) {
                    case "getParam" -> values.get((String) args[0]);
                    case "params" -> values;
                    case "path" -> path;
                    default -> null;
                });
        RoutingContext context = proxy(RoutingContext.class,
                (proxy, method, args) -> method.getName().equals("request") ? request : null);
        return ParameterExtractor.extractParameters(fixtureMethod(name), context);
    }

    private static Method fixtureMethod(String name) {
        return Arrays.stream(ParameterDefaultsTest.class.getDeclaredMethods())
                .filter(method -> method.getName().equals(name))
                .findFirst()
                .orElseThrow();
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler));
    }

    @Test
    void missingPrimitivesUseTheirJavaDefaults() {
        assertArrayEquals(
                new Object[] {false, '\0', (byte) 0, (short) 0, 0, 0L, 0F, 0D}, extract("primitives", Map.of()));
    }

    @Test
    void missingReferencesStayNull() {
        assertArrayEquals(new Object[] {null, null}, extract("nullable", Map.of()));
    }

    @Test
    void annotationDefaultsPrecedePrimitiveDefaultsAndExplicitValuesWin() {
        assertArrayEquals(new Object[] {true, 17}, extract("defaults", Map.of()));
        assertArrayEquals(new Object[] {false, 18}, extract("defaults", Map.of("b", "false", "i", "18")));
    }

    @Test
    void missingPrimitiveDefaultsApplyToEverySupportedParameterSource() {
        assertArrayEquals(new Object[] {0, 0, 0, 0, 0}, extract("sources", Map.of()));
    }

    @Test
    void suppliedValuesAreConvertedAndMalformedValuesAreNotDefaulted() {
        assertArrayEquals(
                new Object[] {true, 'Z', (byte) 1, (short) 2, 3, 4L, 5F, 6D},
                extract(
                        "primitives",
                        Map.of("b", "true", "c", "Z", "y", "1", "s", "2", "i", "3", "l", "4", "f", "5", "d", "6")));
        NotFoundException failure = assertThrows(NotFoundException.class,
                () -> extract("defaults", Map.of("i", "invalid")));
        assertEquals(404, failure.getResponse().getStatus());
        assertInstanceOf(NumberFormatException.class, failure.getCause());
    }

    @Test
    void queryCollectionsPreserveTheirOrderAndMultiplicityContracts() {
        MultiMap query = MultiMap.caseInsensitiveMultiMap()
                .add("i", "3").add("i", "1").add("i", "3")
                .add("text", "").add("text", "a,b");
        Object[] result = extract("collections", query);

        assertEquals(3, result[0]);
        assertEquals(List.of(3, 1, 3), result[1]);
        assertEquals(Set.of(1, 3), result[2]);
        SortedSet<?> sorted = assertInstanceOf(SortedSet.class, result[3]);
        assertIterableEquals(List.of(1, 3), sorted);
        assertEquals(List.of("", "a,b"), result[4]);
        assertThrows(UnsupportedOperationException.class, ((List<?>) result[1])::clear);
        assertThrows(UnsupportedOperationException.class, ((Set<?>) result[2])::clear);
        assertThrows(UnsupportedOperationException.class, sorted::clear);
    }

    @Test
    void missingQueryCollectionsAreEmptyOrContainOneDefaultValue() {
        Object[] result = extract("collections", Map.of());

        assertNull(result[0]);
        assertEquals(List.of(), result[1]);
        assertEquals(Set.of(), result[2]);
        assertTrue(assertInstanceOf(SortedSet.class, result[3]).isEmpty());
        assertEquals(List.of("fallback"), result[4]);
    }

    @Test
    void malformedRepeatedQueryValueProducesNotFound() {
        MultiMap query = MultiMap.caseInsensitiveMultiMap().add("i", "3").add("i", "invalid");
        NotFoundException failure = assertThrows(NotFoundException.class, () -> extract("collections", query));

        assertEquals(404, failure.getResponse().getStatus());
        assertInstanceOf(NumberFormatException.class, failure.getCause());
    }

    @Test
    void enumConversionUsesTheNameAndMatrixConversionUsesTheFirstMatchingSegment() {
        MultiMap query = MultiMap.caseInsensitiveMultiMap().add("mode", "ACTIVE");
        assertArrayEquals(new Object[] {Mode.ACTIVE, 7},
                extract("enumAndMatrix", query, "/parent;size=7/child;size=9"));

        NotFoundException failure = assertThrows(NotFoundException.class,
                () -> extract("enumAndMatrix", Map.of("mode", "active")));
        assertEquals(404, failure.getResponse().getStatus());
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
    }

    @Test
    void bindsPresentRequestSourcesAndDescribesTheirMetadata() {
        HttpServerRequest request = proxy(HttpServerRequest.class, (proxy, method, args) -> switch (method.getName()) {
            case "getHeader" -> "X-Count".equals(args[0]) ? "32767" : null;
            case "getCookie" -> "visits".equals(args[0]) ? Cookie.cookie("visits", "2147483648") : null;
            case "getFormAttribute" -> "active".equals(args[0]) ? "true" : null;
            case "path" -> "/products;other=2;size/order;size=7";
            default -> throw new AssertionError(method);
        });
        RoutingContext context = proxy(RoutingContext.class, (proxy, method, args) -> switch (method.getName()) {
            case "request" -> request;
            case "pathParam" -> "id".equals(args[0]) ? "42" : null;
            case "get" -> null; // no matched route, so no application providers
            default -> throw new AssertionError(method);
        });

        Method method = fixtureMethod("requestSources");
        Object[] bound = ParameterExtractor.extractParameters(method, context);
        assertArrayEquals(new Object[] {42, Short.MAX_VALUE, 2147483648L, true, 7}, Arrays.copyOf(bound, 5));
        assertNotNull(bound[5], "a bean parameter is instantiated");
        List<ParameterInfo> metadata = ParameterExtractor.getParameterInfo(method);
        assertEquals(List.of(PATH, HEADER, COOKIE, FORM, MATRIX, BEAN),
                metadata.stream().map(ParameterInfo::getType).toList());
        assertEquals(List.of("id", "X-Count", "visits", "active", "size"),
                metadata.subList(0, 5).stream().map(ParameterInfo::getName).toList());
        assertEquals(List.of(int.class, short.class, long.class, boolean.class, int.class, Object.class),
                metadata.stream().map(ParameterInfo::getJavaType).toList());
    }

    @Test
    void binaryBodyPreservesBytesAndTreatsAnEmptyBufferAsAbsent() {
        byte[] bytes = {0, 42, (byte) 255};
        assertArrayEquals(bytes, assertInstanceOf(byte[].class, extractPayload(Buffer.buffer(bytes))));
        assertNull(extractPayload(Buffer.buffer()));
    }

    private static Object extractPayload(Buffer buffer) {
        RequestBody body = proxy(RequestBody.class, (proxy, method, args) -> {
            assertEquals("buffer", method.getName());
            return buffer;
        });
        RoutingContext context = proxy(RoutingContext.class, (proxy, method, args) -> {
            // the request carries no matched route, so the provider lookups find nothing
            if (method.getName().equals("get")) return null;
            // an empty body is checked for a URL-encoded form, which this request is not
            if (method.getName().equals("request")) return proxy(io.vertx.core.http.HttpServerRequest.class, (p, m, a) -> null);
            assertEquals("body", method.getName());
            return body;
        });
        return ParameterExtractor.extractParameters(fixtureMethod("payload"), context)[0];
    }

    @Test
    void queryConversionFallsThroughThrowingFactoriesInOrder() {
        assertArrayEquals(new Object[] {
                        new ByValueOf("valueOf:example"), new ByFromString("fromString:example"),
                        new ByConstructor("example")
                },
                extract("factories", Map.of("value", "example")));
        NotFoundException failure = assertThrows(NotFoundException.class,
                () -> extract("unsupportedType", Map.of("value", "example")));
        assertEquals(404, failure.getResponse().getStatus());
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
    }

    @Test
    void queryCollectionWithWildcardElementTypeIsRejected() {
        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> extract("wildcardCollection", Map.of("value", "1")));
        assertTrue(failure.getMessage().startsWith("Unsupported query parameter element type:"));
    }
}
