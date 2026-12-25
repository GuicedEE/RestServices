// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Vertx;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Times the request hot path for a plain object, a {@code Uni} and a route with a response filter, so a change to the
 * provider subsystem shows in microseconds per request. The figures go to the console and to
 * {@code target/hot-path-timing.txt}; the only assertion is that every route answers correctly and promptly.
 * It runs only with {@code -Drest.hotpath=true}, because it takes about a minute.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfSystemProperty(named = "rest.hotpath", matches = "true")
public class HotPathTimingTest {
    private static final int WARMUP = 3_000;
    private static final int MEASURED = 10_000;
    private static final int ROUNDS = 5;
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", TimingApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/time");
        IGuiceContext.registerModule(TimingApplication.class);
        IGuiceContext.instance().inject();
        TestServerReady.waitForServer();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    void stop() throws Exception {
        if (client != null) client.close();
        IGuiceContext.get(Vertx.class).close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        System.clearProperty("REST_APPLICATION_CLASS");
        System.clearProperty("REST_APPLICATION_PATH");
    }

    @Test
    void measuresTheThreeHotPaths() throws Exception {
        var report = new StringBuilder();
        for (String route : new String[]{"plain", "uni", "filtered"}) {
            assertEquals(200, get("/time/hot/" + route).statusCode(), route);
            for (int i = 0; i < WARMUP; i++) get("/time/hot/" + route);
            double[] rounds = new double[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                long started = System.nanoTime();
                for (int i = 0; i < MEASURED; i++) get("/time/hot/" + route);
                rounds[round] = (System.nanoTime() - started) / 1_000.0 / MEASURED;
            }
            Arrays.sort(rounds);
            double median = rounds[ROUNDS / 2];
            assertTrue(median < 20_000, route + " took " + median + " us per request");
            report.append(String.format("%-9s median %.1f us/request  best %.1f  worst %.1f  (%d requests x %d rounds)%n",
                    route, median, rounds[0], rounds[ROUNDS - 1], MEASURED, ROUNDS));
        }
        System.out.println("HOT-PATH TIMING" + System.lineSeparator() + report);
        Files.writeString(java.nio.file.Path.of("target", "hot-path-timing.txt"), report.toString());
    }

    /**
     * Many requests in flight at once, so the server is the bottleneck instead of one sequential client. The figure is
     * requests per second; the routes differ only in the work the server does for them.
     */
    @Test
    void measuresConcurrentThroughput() throws Exception {
        var report = new StringBuilder();
        var routes = new String[][]{{"plain", "/time/hot/plain"}, {"convert", "/time/hot/convert?level=7"},
                {"bean", "/time/hot/bean?name=n&page=3"}, {"located", "/time/hot/located/hello"}};
        int clients = 64, perClient = 400, rounds = 7;
        for (var route : routes) {
            assertEquals(200, get(route[1]).statusCode(), route[0]);
            run(route[1], clients, perClient); // warm-up
            run(route[1], clients, perClient);
            double[] throughput = new double[rounds];
            for (int round = 0; round < rounds; round++) {
                long started = System.nanoTime();
                run(route[1], clients, perClient);
                throughput[round] = clients * (double) perClient / ((System.nanoTime() - started) / 1e9);
            }
            Arrays.sort(throughput);
            report.append(String.format("%-8s median %.0f req/s  best %.0f  worst %.0f  (%d clients x %d requests x %d rounds)%n",
                    route[0], throughput[rounds / 2], throughput[rounds - 1], throughput[0], clients, perClient, rounds));
        }
        System.out.println("CONCURRENT THROUGHPUT" + System.lineSeparator() + report);
        Files.writeString(java.nio.file.Path.of("target", "hot-path-throughput.txt"), report.toString());
    }

    private void run(String path, int clients, int perClient) throws Exception {
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int c = 0; c < clients; c++) {
                tasks.add(pool.submit(() -> {
                    for (int i = 0; i < perClient; i++) {
                        if (get(path).statusCode() != 200) throw new IllegalStateException(path);
                    }
                    return null;
                }));
            }
            for (var task : tasks) task.get(120, TimeUnit.SECONDS);
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:8080" + path))
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }

    public static class TimingApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(HotResource.class, Stamp.class);
        }
    }

    @NameBinding
    @Target({ElementType.TYPE, ElementType.METHOD})
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Stamped {}

    public record Payload(String name, int value) {}

    @Path("hot")
    public static class HotResource {
        @GET
        @Path("plain")
        @Produces(MediaType.APPLICATION_JSON)
        public Payload plain() {
            return new Payload("plain", 1);
        }

        @GET
        @Path("uni")
        @Produces(MediaType.APPLICATION_JSON)
        public Uni<Payload> uni() {
            return Uni.createFrom().item(new Payload("uni", 2));
        }

        @GET
        @Path("convert")
        @Produces(MediaType.TEXT_PLAIN)
        public String convert(@QueryParam("level") Level level) {
            return "level" + level.value;
        }

        @GET
        @Path("bean")
        @Produces(MediaType.TEXT_PLAIN)
        public String bean(@BeanParam Filters filters) {
            return filters.name + ":" + filters.page;
        }

        @Path("located")
        public Located located() {
            return new Located();
        }

        @GET
        @Path("filtered")
        @Stamped
        @Produces(MediaType.APPLICATION_JSON)
        public Payload filtered() {
            return new Payload("filtered", 3);
        }
    }

    public static class Located {
        @GET
        @Path("hello")
        @Produces(MediaType.TEXT_PLAIN)
        public String hello() {
            return "located";
        }
    }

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

    @Stamped
    public static class Stamp implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Stamp", "1");
        }
    }
}
