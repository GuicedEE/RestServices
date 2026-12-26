// SPDX-License-Identifier: Apache-2.0
package com.guicedee.rest.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.rest.pathing.RestDiagnostics;
import io.vertx.core.Vertx;
import jakarta.annotation.Priority;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NameBinding;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.BeanParam;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.DynamicFeature;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Application;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.FeatureContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import jakarta.ws.rs.ext.MessageBodyReader;
import jakarta.ws.rs.ext.MessageBodyWriter;
import jakarta.ws.rs.ext.ParamConverter;
import jakarta.ws.rs.ext.ParamConverterProvider;
import jakarta.ws.rs.ext.Provider;
import jakarta.ws.rs.ext.Providers;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import jakarta.ws.rs.ext.WriterInterceptor;
import jakarta.ws.rs.ext.WriterInterceptorContext;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.annotation.Annotation;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Entity providers, interceptors, filters, features, converters and server-sent events of one application. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class ProviderSubsystemIntegrationTest {
    private HttpClient client;

    @BeforeAll
    void start() throws Exception {
        System.setProperty("REST_APPLICATION_CLASS", ProviderApplication.class.getName());
        System.setProperty("REST_APPLICATION_PATH", "/api");
        IGuiceContext.registerModule(ProviderApplication.class);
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
    void anApplicationWriterSerialisesItsTypeAndTheMatchingReaderReadsIt() throws Exception {
        var written = send("GET", "/api/probe/tag", null, "Accept", "text/x-tag");
        assertEquals("tag:alpha", written.body());
        assertTrue(written.headers().firstValue("Content-Type").orElseThrow().startsWith("text/x-tag"));
        var echoed = send("POST", "/api/probe/echo", "tag:beta", "Content-Type", "text/x-tag");
        assertEquals("beta!", echoed.body(), "the application-wide reader interceptor appends a marker to every entity read");
    }

    @Test
    void aWriterThatDeclaresTheOnlyMediaTypeChoosesItWithoutAnAcceptHeader() throws Exception {
        var written = send("GET", "/api/probe/tagdefault", null);
        assertEquals("tag:alpha", written.body());
        assertTrue(written.headers().firstValue("Content-Type").orElseThrow().startsWith("text/x-tag"));
    }

    @Test
    void aNameBoundWriterInterceptorOnlyWrapsTheMethodsItIsBoundTo() throws Exception {
        assertEquals("LOUD", send("GET", "/api/probe/loud", null).body());
        assertEquals("quiet", send("GET", "/api/probe/quiet", null).body());
    }

    @Test
    void aGlobalReaderInterceptorWrapsEveryEntityRead() throws Exception {
        assertEquals("[plain!]", send("POST", "/api/probe/text", "plain", "Content-Type", "text/plain").body());
    }

    @Test
    void aUrlEncodedEntityIsHandedToAnEntityParameterAsTheRawBody() throws Exception {
        var echoed = send("POST", "/api/probe/anything", "a=1&b=two", "Content-Type", "application/x-www-form-urlencoded");
        assertEquals("[a=1&b=two!]", echoed.body());
        var bare = send("POST", "/api/probe/anything", "string", "Content-Type", "application/x-www-form-urlencoded");
        assertEquals("[string!]", bare.body());
    }

    @Test
    void aMultipartEntityIsHandedToAnEntityParameterAsTheRawBody() throws Exception {
        String body = "--XyZ\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\none\r\n--XyZ--\r\n";
        var echoed = send("POST", "/api/probe/anything", body, "Content-Type", "multipart/form-data; boundary=XyZ");
        assertEquals("[" + body + "!]", echoed.body());
        var bare = send("POST", "/api/probe/anything", "string", "Content-Type", "multipart/form-data; boundary=XyZ");
        assertEquals("[string!]", bare.body());
        assertEquals("[plain!]", send("POST", "/api/probe/anything", "plain", "Content-Type", "text/plain").body(),
                "other requests keep their length headers and body handling");
    }

    @Test
    void aMultipartEntityIsHeldInMemoryOnlyWithinTheConfiguredLimit() throws Exception {
        String type = "multipart/form-data; boundary=XyZ";
        String within = "x".repeat(1024 * 1024);
        assertEquals("[" + within + "!]", send("POST", "/api/probe/anything", within, "Content-Type", type).body());
        var over = send("POST", "/api/probe/anything", "y".repeat(11 * 1024 * 1024), "Content-Type", type);
        assertEquals(413, over.statusCode(), "the default limit of 10 MiB refuses a larger raw multipart entity");
        assertEquals("[ok!]", send("POST", "/api/probe/anything", "ok", "Content-Type", type).body(),
                "the next request is served normally");
    }

    @Test
    void aMultipartRequestStillFillsTheFormParametersOfAMethodThatDeclaresThem() throws Exception {
        String body = "--XyZ\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\none\r\n--XyZ--\r\n";
        var form = send("POST", "/api/probe/formfield", body, "Content-Type", "multipart/form-data; boundary=XyZ");
        assertEquals("a=one", form.body());
    }

    @Test
    void aContentLanguageHeaderIsReadBackAsALocale() throws Exception {
        assertEquals("L=en-US", send("PUT", "/api/probe/lang", "x", "Content-Language", "en-us", "Content-Type", "text/plain").body());
        assertEquals("L=fr-CA", send("PUT", "/api/probe/lang", "x", "Content-Language", "fr-CA", "Content-Type", "*/*").body());
    }

    @Test
    void anEscapedPathCharacterMatchesTheCharacterItStandsFor() throws Exception {
        assertEquals("bang", send("GET", "/api/probe/enc!", null).body());
        assertEquals("bang", send("GET", "/api/probe/enc%21", null).body());
        assertEquals("space", send("GET", "/api/probe/sp%20ace", null).body());
        assertEquals(404, send("GET", "/api/probe/sp%2Face", null).statusCode());
    }

    @Test
    void varyingTheContentTypeParametersDoesNotGrowTheProviderCache() throws Exception {
        send("POST", "/api/probe/echo", "tag:warm", "Content-Type", "text/x-tag");
        long before = RestDiagnostics.candidateLists();
        for (int index = 0; index < 300; index++) {
            var reply = send("POST", "/api/probe/echo", "tag:x", "Content-Type", "text/x-tag; charset=utf-8; random=" + index);
            assertEquals(200, reply.statusCode());
        }
        assertEquals(before, RestDiagnostics.candidateLists(), "the candidate lists are cached by media type and subtype only");
    }

    @Test
    void aClientCannotGrowTheReaderCacheWithMediaTypesNoProviderNames() throws Exception {
        assertEquals("[x!]", send("POST", "/api/probe/free", "x", "Content-Type", "text/x-sub-warm").body());
        assertEquals("[x!]", send("POST", "/api/probe/free", "x", "Content-Type", "other/x-sub-warm").body());
        long before = RestDiagnostics.candidateLists();
        for (int index = 0; index < 300; index++) {
            assertEquals("[x!]", send("POST", "/api/probe/free", "x", "Content-Type", "text/x-sub" + index).body());
            assertEquals("[x!]", send("POST", "/api/probe/free", "x", "Content-Type", "other" + index + "/x-sub" + index).body());
        }
        assertEquals(before, RestDiagnostics.candidateLists(),
                "every media type no provider names shares one candidate list for its family");
    }

    @Test
    void aClientCannotGrowTheWriterCacheWithAcceptValuesNoProviderNames() throws Exception {
        send("GET", "/api/probe/freeout", null, "Accept", "text/x-sub-warm");
        send("GET", "/api/probe/freeout", null, "Accept", "other/x-sub-warm");
        long before = RestDiagnostics.candidateLists();
        for (int index = 0; index < 300; index++) {
            send("GET", "/api/probe/freeout", null, "Accept", "text/x-sub" + index);
            send("GET", "/api/probe/freeout", null, "Accept", "other" + index + "/x-sub" + index + ", text/x-tag;q=0.1");
        }
        assertEquals(before, RestDiagnostics.candidateLists(),
                "every Accept value no provider names shares one candidate list for its family");
        assertEquals("tag:alpha", send("GET", "/api/probe/freeout", null, "Accept", "text/x-tag").body(),
                "a type a provider names is still served by that provider");
        assertEquals("tag:alpha", send("GET", "/api/probe/freeout", null, "Accept", "text/*").body());
        assertEquals("tag:alpha", send("GET", "/api/probe/freeout", null, "Accept", "*/*").body());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "rest.hotpath", matches = "true")
    void timesTheProviderLookup() throws Exception {
        var report = send("GET", "/api/probe/lookupbench?calls=400000", null);
        assertEquals(200, report.statusCode());
        System.out.println("LOOKUP TIMING" + System.lineSeparator() + report.body());
        java.nio.file.Files.writeString(java.nio.file.Path.of("target", "lookup-timing.txt"), report.body());
    }

    @Test
    void aSubResourceClassIsScannedOnceNotOnEveryRequest() throws Exception {
        assertEquals("located", send("GET", "/api/probe/located/hello", null).body());
        long scans = RestDiagnostics.resourceScans();
        long matchers = RestDiagnostics.locatedMatchers();
        for (int index = 0; index < 100; index++) {
            assertEquals("located", send("GET", "/api/probe/located/hello", null).body());
        }
        assertEquals(scans, RestDiagnostics.resourceScans(), "no scan after the first request");
        assertEquals(matchers, RestDiagnostics.locatedMatchers(), "the matcher is reused");
    }

    @Test
    void theStringConversionOfATypeIsResolvedOnce() throws Exception {
        assertEquals("level3", send("GET", "/api/probe/level?level=3", null).body());
        long plans = RestDiagnostics.conversionPlans();
        for (int index = 0; index < 100; index++) {
            assertEquals("level" + index, send("GET", "/api/probe/level?level=" + index, null).body());
        }
        assertEquals(plans, RestDiagnostics.conversionPlans());
    }

    @Test
    void theBeanParameterPlanIsResolvedOnce() throws Exception {
        assertEquals("a:1", send("GET", "/api/probe/bean?name=a&page=1", null).body());
        long plans = RestDiagnostics.beanPlans();
        for (int index = 0; index < 100; index++) {
            assertEquals("n:" + index, send("GET", "/api/probe/bean?name=n&page=" + index, null).body());
        }
        assertEquals(plans, RestDiagnostics.beanPlans());
    }

    @Test
    void aResponseFilterMayGiveAnEmptyResponseAnEntityAndMediaType() throws Exception {
        var replaced = send("GET", "/api/probe/empty", null, "X-Set-Entity", "yes", "Accept", "*/*");
        assertEquals(200, replaced.statusCode());
        assertEquals("replaced", replaced.body());
        assertTrue(replaced.headers().firstValue("Content-Type").orElseThrow().startsWith("application/svg+xml"));
    }

    @Test
    void aPostMatchingFilterMayAbortTheRequest() throws Exception {
        var aborted = send("GET", "/api/probe/quiet", null, "X-Abort", "yes");
        assertEquals(418, aborted.statusCode());
        assertEquals("aborted", aborted.body());
        assertEquals(200, send("GET", "/api/probe/quiet", null).statusCode());
    }

    @Test
    void aPreMatchingFilterMayRewriteTheRequestUri() throws Exception {
        assertEquals("quiet", send("GET", "/api/legacy", null).body());
    }

    @Test
    void responseFiltersRunInDescendingPriorityOrder() throws Exception {
        var response = send("GET", "/api/probe/quiet", null);
        assertEquals("200,100", String.join(",", response.headers().allValues("X-Stamp")));
    }

    @Test
    void aDynamicFeatureBindsAFilterToOneMethod() throws Exception {
        assertEquals("on", send("GET", "/api/probe/dynamic", null).headers().firstValue("X-Dynamic").orElse("off"));
        assertEquals("off", send("GET", "/api/probe/quiet", null).headers().firstValue("X-Dynamic").orElse("off"));
    }

    @Test
    void aParamConverterProviderConvertsQueryParameters() throws Exception {
        assertEquals("tag:gamma", send("GET", "/api/probe/convert?tag=gamma", null, "Accept", "text/x-tag").body());
    }

    @Test
    void theProvidersContextReachesTheRegisteredProviders() throws Exception {
        assertEquals("reader=true,writer=true", send("GET", "/api/probe/providers", null).body());
    }

    @Test
    void aResourceConstructorMayTakeContextValues() throws Exception {
        assertEquals("constructed:/api/ctor", send("GET", "/api/ctor", null).body());
    }

    @Test
    void annotationsOnAnInterfaceMethodApplyToItsImplementation() throws Exception {
        var response = send("GET", "/api/inherited", null);
        assertEquals("pong", response.body());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/plain"));
    }

    @Test
    void serverSentEventsAreWrittenThroughTheEventSink() throws Exception {
        var response = send("GET", "/api/probe/events", null, "Accept", "text/event-stream");
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("text/event-stream"));
        assertEquals("event: greeting\nid: 1\ndata: one\n\ndata: two\n\n", response.body());
    }

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:8080" + path)).timeout(Duration.ofSeconds(5))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    public static class ProviderApplication extends Application {
        @Override
        public Set<Class<?>> getClasses() {
            return Set.of(ProbeResource.class, LegacyResource.class, CtorResource.class, InheritedResource.class,
                    TagWriter.class, TagReader.class, LoudInterceptor.class, BangInterceptor.class,
                    AbortFilter.class, RewriteFilter.class, EntityFilter.class, StampOne.class, StampTwo.class, DynamicBinder.class,
                    TagConverters.class);
        }
    }

    public static final class Tag {
        final String value;

        public Tag(String value) {
            this.value = value;
        }
    }

    @NameBinding
    @Target({ElementType.TYPE, ElementType.METHOD})
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Loud {}

    @Path("probe")
    public static class ProbeResource {
        @Context
        private Providers providers;

        @GET
        @Path("tag")
        public Tag tag() {
            return new Tag("alpha");
        }

        @GET
        @Path("tagdefault")
        public Tag tagDefault() {
            return new Tag("alpha");
        }

        @POST
        @Path("echo")
        @Consumes("text/x-tag")
        @Produces(MediaType.TEXT_PLAIN)
        public String echo(Tag tag) {
            return tag.value;
        }

        @POST
        @Path("free")
        @Produces(MediaType.TEXT_PLAIN)
        public String free(String text) {
            return "[" + text + "]";
        }

        @GET
        @Path("freeout")
        public Tag freeOut() {
            return new Tag("alpha");
        }

        @GET
        @Path("lookupbench")
        @Produces(MediaType.TEXT_PLAIN)
        public String lookupBench(@QueryParam("calls") int calls) {
            var none = new Annotation[0];
            var tag = MediaType.valueOf("text/x-tag");
            var unseen = new MediaType[64];
            for (int i = 0; i < unseen.length; i++) unseen[i] = MediaType.valueOf("text/x-sub" + i);
            var report = new StringBuilder();
            long sink = 0;
            var names = new String[]{"known reader", "known writer", "unseen reader", "unseen writer"};
            for (int mode = 0; mode < names.length; mode++) {
                var name = names[mode];
                double[] rounds = new double[7];
                for (int round = -2; round < 7; round++) { // two warm-up rounds
                    long started = System.nanoTime();
                    for (int i = 0; i < calls; i++) {
                        switch (mode) {
                            case 0 -> sink += providers.getMessageBodyReader(Tag.class, Tag.class, none, tag) == null ? 0 : 1;
                            case 1 -> sink += providers.getMessageBodyWriter(Tag.class, Tag.class, none, tag) == null ? 0 : 1;
                            case 2 -> sink += providers.getMessageBodyReader(String.class, String.class, none, unseen[i & 63]) == null ? 0 : 1;
                            default -> sink += providers.getMessageBodyWriter(String.class, String.class, none, unseen[i & 63]) == null ? 0 : 1;
                        }
                    }
                    if (round >= 0) rounds[round] = (System.nanoTime() - started) / (double) calls;
                }
                java.util.Arrays.sort(rounds);
                report.append(String.format("%-14s median %.0f ns/call  best %.0f  worst %.0f  (%d calls x 7 rounds)%n",
                        name, rounds[3], rounds[0], rounds[6], calls));
            }
            return report + "sink " + sink;
        }

        @POST
        @Path("text")
        @Consumes(MediaType.TEXT_PLAIN)
        @Produces(MediaType.TEXT_PLAIN)
        public String text(String text) {
            return "[" + text + "]";
        }

        @GET
        @Path("enc%21")
        @Produces(MediaType.TEXT_PLAIN)
        public String bang() {
            return "bang";
        }

        @GET
        @Path("sp%20ace")
        @Produces(MediaType.TEXT_PLAIN)
        public String space() {
            return "space";
        }

        @Path("located")
        public LocatedResource located() {
            return new LocatedResource();
        }

        @GET
        @Path("level")
        @Produces(MediaType.TEXT_PLAIN)
        public String level(@QueryParam("level") Level level) {
            return "level" + level.value;
        }

        @GET
        @Path("bean")
        @Produces(MediaType.TEXT_PLAIN)
        public String bean(@BeanParam Filters filters) {
            return filters.name + ":" + filters.page;
        }

        @GET
        @Path("empty")
        public Response empty() {
            return Response.ok().build();
        }

        @POST
        @Path("anything")
        @Produces(MediaType.TEXT_PLAIN)
        public String anything(String entity) {
            return "[" + entity + "]";
        }

        @jakarta.ws.rs.PUT
        @Path("lang")
        @Produces(MediaType.TEXT_PLAIN)
        public String lang(@Context jakarta.ws.rs.core.HttpHeaders headers, String ignored) {
            return "L=" + headers.getLanguage().toLanguageTag();
        }

        @POST
        @Path("formfield")
        @Produces(MediaType.TEXT_PLAIN)
        public String formField(@jakarta.ws.rs.FormParam("a") String a) {
            return "a=" + a;
        }

        @GET
        @Path("loud")
        @Loud
        @Produces(MediaType.TEXT_PLAIN)
        public String loud() {
            return "loud";
        }

        @GET
        @Path("quiet")
        @Produces(MediaType.TEXT_PLAIN)
        public String quiet() {
            return "quiet";
        }

        @GET
        @Path("dynamic")
        @Produces(MediaType.TEXT_PLAIN)
        public String dynamic() {
            return "dynamic";
        }

        @GET
        @Path("convert")
        public Tag convert(@QueryParam("tag") Tag tag) {
            return tag;
        }

        @GET
        @Path("providers")
        @Produces(MediaType.TEXT_PLAIN)
        public String providers() {
            return "reader=" + (providers.getMessageBodyReader(Tag.class, Tag.class, new Annotation[0],
                    MediaType.valueOf("text/x-tag")) instanceof TagReader)
                    + ",writer=" + (providers.getMessageBodyWriter(Tag.class, Tag.class, new Annotation[0],
                    MediaType.valueOf("text/x-tag")) instanceof TagWriter);
        }

        @GET
        @Path("events")
        @Produces(MediaType.SERVER_SENT_EVENTS)
        public void events(@Context SseEventSink sink, @Context Sse sse) throws java.io.IOException {
            try {
                sink.send(sse.newEventBuilder().name("greeting").id("1").data("one").build());
                sink.send(sse.newEvent("two"));
            } finally {
                sink.close();
            }
        }
    }

    public static class LocatedResource {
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

    @Path("legacy")
    public static class LegacyResource {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String unreachable() {
            return "legacy";
        }
    }

    @Path("ctor")
    public static class CtorResource {
        private final UriInfo info;

        public CtorResource(@Context UriInfo info) {
            this.info = info;
        }

        @GET
        @Produces(MediaType.TEXT_PLAIN)
        public String ctor() {
            return "constructed:" + info.getPath().replaceFirst("^/?", "/api/");
        }
    }

    public interface Contract {
        @GET
        @Produces(MediaType.TEXT_PLAIN)
        String ping();
    }

    @Path("inherited")
    public static class InheritedResource implements Contract {
        @Override
        public String ping() {
            return "pong";
        }
    }

    @Produces("text/x-tag")
    public static class TagWriter implements MessageBodyWriter<Tag> {
        @Override
        public boolean isWriteable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Tag.class;
        }

        @Override
        public void writeTo(Tag tag, Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                            MultivaluedMap<String, Object> httpHeaders, OutputStream out) throws IOException {
            out.write(("tag:" + tag.value).getBytes(StandardCharsets.UTF_8));
        }
    }

    @Consumes("text/x-tag")
    public static class TagReader implements MessageBodyReader<Tag> {
        @Override
        public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
            return type == Tag.class;
        }

        @Override
        public Tag readFrom(Class<Tag> type, Type genericType, Annotation[] annotations, MediaType mediaType,
                            MultivaluedMap<String, String> httpHeaders, InputStream in) throws IOException {
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return new Tag(text.startsWith("tag:") ? text.substring(4) : text);
        }
    }

    @Loud
    public static class LoudInterceptor implements WriterInterceptor {
        @Override
        public void aroundWriteTo(WriterInterceptorContext context) throws IOException {
            context.setEntity(String.valueOf(context.getEntity()).toUpperCase());
            context.proceed();
        }
    }

    public static class BangInterceptor implements ReaderInterceptor {
        @Override
        public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
            String text = new String(context.getInputStream().readAllBytes(), StandardCharsets.UTF_8) + "!";
            context.setInputStream(new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
            return context.proceed();
        }
    }

    @Priority(10)
    public static class AbortFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            if (request.getHeaderString("X-Abort") != null) {
                request.abortWith(Response.status(418).entity("aborted").type(MediaType.TEXT_PLAIN).build());
            }
        }
    }

    @PreMatching
    public static class RewriteFilter implements ContainerRequestFilter {
        @Override
        public void filter(ContainerRequestContext request) {
            var uri = request.getUriInfo();
            if (uri.getPath().endsWith("legacy")) {
                request.setRequestUri(uri.getBaseUriBuilder().path("probe/quiet").build());
            }
        }
    }

    @Priority(300)
    public static class EntityFilter implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            if (request.getHeaderString("X-Set-Entity") != null) {
                response.setEntity("replaced", new Annotation[0], MediaType.valueOf("application/svg+xml"));
            }
        }
    }

    @Priority(100)
    public static class StampOne implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().add("X-Stamp", "100");
        }
    }

    @Priority(200)
    public static class StampTwo implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().add("X-Stamp", "200");
        }
    }

    public static class DynamicBinder implements DynamicFeature {
        @Override
        public void configure(ResourceInfo info, FeatureContext context) {
            if (info.getResourceMethod().getName().equals("dynamic")) context.register(DynamicStamp.class);
        }
    }

    public static class DynamicStamp implements ContainerResponseFilter {
        @Override
        public void filter(ContainerRequestContext request, ContainerResponseContext response) {
            response.getHeaders().putSingle("X-Dynamic", "on");
        }
    }

    public static class TagConverters implements ParamConverterProvider {
        @Override
        @SuppressWarnings("unchecked")
        public <T> ParamConverter<T> getConverter(Class<T> rawType, Type genericType, Annotation[] annotations) {
            if (rawType != Tag.class) return null;
            return (ParamConverter<T>) new ParamConverter<Tag>() {
                @Override
                public Tag fromString(String value) {
                    return new Tag(value);
                }

                @Override
                public String toString(Tag value) {
                    return value.value;
                }
            };
        }
    }
}
