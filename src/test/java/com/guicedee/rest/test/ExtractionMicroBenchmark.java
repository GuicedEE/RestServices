// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.rest.pathing.ParameterExtractor;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.QueryParam;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Times parameter extraction in-process, with no network and no client, so the cost of converting a string parameter
 * and of binding a bean parameter shows in nanoseconds per call. It runs only with {@code -Drest.hotpath=true} and
 * writes {@code target/extraction-timing.txt}.
 */
@EnabledIfSystemProperty(named = "rest.hotpath", matches = "true")
class ExtractionMicroBenchmark {
    private static final int WARMUP = 400_000;
    private static final int MEASURED = 400_000;
    private static final int ROUNDS = 7;

    public static final class Level {
        final int value;

        public Level(String text) {
            this.value = Integer.parseInt(text);
        }
    }

    public static class Filters {
        final String name;
        final int page;

        public Filters(@QueryParam("name") String name, @QueryParam("page") int page) {
            this.name = name;
            this.page = page;
        }
    }

    public static class Target {
        public void converted(@QueryParam("level") Level level) {}

        public void beaned(@BeanParam Filters filters) {}

        public void plain(@QueryParam("name") String name) {}
    }

    @Test
    void timesParameterExtraction() throws Exception {
        MultiMap query = MultiMap.caseInsensitiveMultiMap();
        query.add("level", "7").add("name", "n").add("page", "3");
        HttpServerRequest request = proxy(HttpServerRequest.class, (proxy, method, args) -> switch (method.getName()) {
            case "getParam" -> query.get((String) args[0]);
            case "params" -> query;
            case "path" -> "/resource";
            default -> null;
        });
        RoutingContext context = proxy(RoutingContext.class,
                (proxy, method, args) -> method.getName().equals("request") ? request : null);
        var report = new StringBuilder();
        for (String name : new String[]{"plain", "converted", "beaned"}) {
            Method method = Arrays.stream(Target.class.getDeclaredMethods()).filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
            assertEquals(1, ParameterExtractor.extractParameters(method, context).length);
            long sink = 0;
            for (int i = 0; i < WARMUP; i++) sink += ParameterExtractor.extractParameters(method, context).length;
            double[] rounds = new double[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                long started = System.nanoTime();
                for (int i = 0; i < MEASURED; i++) sink += ParameterExtractor.extractParameters(method, context).length;
                rounds[round] = (System.nanoTime() - started) / (double) MEASURED;
            }
            Arrays.sort(rounds);
            report.append(String.format("%-9s median %.0f ns/call  best %.0f  worst %.0f  (%d calls x %d rounds, sink %d)%n",
                    name, rounds[ROUNDS / 2], rounds[0], rounds[ROUNDS - 1], MEASURED, ROUNDS, sink));
        }
        System.out.println("EXTRACTION TIMING" + System.lineSeparator() + report);
        Files.writeString(java.nio.file.Path.of("target", "extraction-timing.txt"), report.toString());
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
