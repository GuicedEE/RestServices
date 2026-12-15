package com.guicedee.rest.test;

import com.guicedee.rest.pathing.ParameterExtractor;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.*;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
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

    private Object[] extract(String name, Map<String, String> values) {
        MultiMap query = MultiMap.caseInsensitiveMultiMap();
        values.forEach(query::add);
        return extract(name, query);
    }

    private Object[] extract(String name, MultiMap values) {
        return extract(name, values, "/resource");
    }

    private Object[] extract(String name, MultiMap values, String path) {
        HttpServerRequest request = (HttpServerRequest) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {HttpServerRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getParam" -> values.get((String) args[0]);
                    case "params" -> values;
                    case "path" -> path;
                    default -> null;
                });
        RoutingContext context = (RoutingContext) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {RoutingContext.class},
                (proxy, method, args) -> method.getName().equals("request") ? request : null);
        Method method = Arrays.stream(getClass().getDeclaredMethods())
                .filter(m -> m.getName().equals(name))
                .findFirst()
                .orElseThrow();
        return ParameterExtractor.extractParameters(method, context);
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
}
