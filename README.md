# Guiced REST Services

REST supports explicit discovery without ClassGraph through `IGuiceDiscovery`. See [SPI registration and compatibility](SPI_DISCOVERY.md).

See [request binding and consumed media types](REQUEST_BINDING.md) for primitive defaults and `@Consumes` validation before resource invocation.

[![Build](https://github.com/GuicedEE/RestServices/actions/workflows/build.yml/badge.svg)](https://github.com/GuicedEE/RestServices/actions/workflows/build.yml)
[![Maven Central](https://img.shields.io/maven-central/v/com.guicedee/rest)](https://github.com/GuicedEE/RestServices)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue)](https://www.apache.org/licenses/LICENSE-2.0)

![Java 25+](https://img.shields.io/badge/Java-25%2B-green)
![Guice 7](https://img.shields.io/badge/Guice-7%2B-green)
![Vert.X 5](https://img.shields.io/badge/Vert.x-5%2B-green)

Lightweight **Jakarta REST (JAX-RS) adapter for Vert.x 5** with full [Guiced](https://github.com/GuicedEE) integration.
Annotate your classes with standard `@Path`, `@GET`, `@POST`, etc. — routes are discovered at startup via ClassGraph and registered on the Vert.x `RouterConfig` automatically. Resource instances are created through Guice, so `@Inject` works everywhere.

Built on [Vert.x 5](https://vertx.io/) · [Jakarta REST](https://jakarta.ee/specifications/restful-ws/) · [Google Guice](https://github.com/google/guice) · JPMS module `com.guicedee.rest` · Java 25+

## 📦 Installation

```xml
<dependency>
  <groupId>com.guicedee</groupId>
  <artifactId>rest</artifactId>
</dependency>
```

<details>
<summary>Gradle (Kotlin DSL)</summary>

```kotlin
implementation("com.guicedee:rest:2.7.0")
```
</details>

## ✨ Features

- **Zero-config route registration** — `OperationRegistry` scans for `@Path`-annotated classes and maps them to Vert.x routes at startup
- **Jakarta REST annotations** — `@Path`, `@GET`, `@POST`, `@PUT`, `@DELETE`, `@PATCH`, `@HEAD`, `@OPTIONS`, `@Produces`, `@Consumes`
- **Parameter binding** — `@PathParam`, `@QueryParam`, `@HeaderParam`, `@CookieParam`, `@FormParam`, `@MatrixParam`, `@BeanParam`
- **Guice-managed resources** — resource classes are obtained from the Guice injector, so `@Inject` just works
- **Reactive support** — methods can return `Uni<T>`, `Future<T>`, or plain values; reactive types run on the event loop, blocking methods are dispatched to a worker pool
- **`@Verticle` worker pools** — resource classes in `@Verticle`-annotated packages automatically use their named worker pool
- **CORS** — annotation-driven (`@Cors`) or environment-variable-driven CORS handler configuration
- **Security** — `@RolesAllowed`, `@PermitAll`, `@DenyAll` with pluggable `AuthenticationHandler` and `AuthorizationProvider`
- **Exception mapping** — `jakarta.ws.rs.ext.ExceptionMapper` SPI + built-in status-code mapping with cause-chain traversal
- **JAX-RS `Response` support** — return `jakarta.ws.rs.core.Response` for full control over status, headers, and entity
- **JSON entity binding** — Jackson 3 is the default through the Guiced `DefaultObjectMapper`. An application can supply a `ContextResolver<Jsonb>` for specific JSON entities.
- **`RestInterceptor` SPI** — hook into request start/end for logging, metrics, or cross-cutting concerns

## 🚀 Quick Start

**Step 1** — Annotate a class with Jakarta REST annotations:

```java
@Path("/hello")
public class HelloResource {

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public String hello() {
        return "Hello, world!";
    }
}
```

**Step 2** — Bootstrap Guiced (routes are discovered and registered automatically):

```java
IGuiceContext.registerModuleForScanning.add("my.app");
IGuiceContext.instance();
```

That's it. `OperationRegistry` discovers `HelloResource`, registers `GET /hello` on the Vert.x router, and the endpoint is live.

## 📐 Architecture

```mermaid
flowchart TD
    n1["Startup"]
    n2["IGuiceContext.instance()"]
    n1 --> n2
    n3["GuicedRestPreStartup<br/>IGuicePreStartup — early init"]
    n2 --> n3
    n4["RestServiceScannerConfig<br/>IGuiceConfigurator — enables annotation scanning"]
    n2 --> n4
    n5["RestModule<br/>IGuiceModule — Guice bindings"]
    n2 --> n5
    n6["GuicedRestRouterConfigurator<br/>VertxRouterConfigurator, order 100 — logging + CORS"]
    n2 --> n6
    n7["OperationRegistry<br/>VertxRouterConfigurator, order 200 — route registration"]
    n2 --> n7
    n8["GuicedRestHttpServerConfigurator<br/>VertxHttpServerConfigurator — server-level hooks"]
    n2 --> n8
```

### Request lifecycle

```
HTTP Request
 → Vert.x Router
   → CORS handler (if configured)
   → SecurityHandler (authentication + authorization check)
   → OperationRegistry.handleRequest()
     → vertx.runOnContext()                       ← event-loop dispatch
       → ParameterExtractor.extractParameters()   ← bind @PathParam, @QueryParam, body, etc.
       → GuiceRestInjectionProvider.getInstance()  ← Guice-managed resource instance
       → method.invoke(instance, params)           ← invoke the resource method
       → ResponseHandler.processResponse()         ← Uni / Future / Response / sync result
     → ResponseHandler.handleException()           ← on failure (ExceptionStatusMapper)
```

Execution is dispatched via `vertx.runOnContext()` to ensure the method runs on the Vert.x event-loop thread, keeping context-local state (e.g. Hibernate Reactive sessions, Mutiny subscriptions) properly associated with the current request.

## 🛣️ Paths

Class-level `@Path` is combined with method-level `@Path`:

```java
@Path("/api")
public class UsersResource {

    @GET
    @Path("/users/{id}")
    public User getUser(@PathParam("id") Long id) {
        return userService.find(id);
    }
}
```

```
GET /api/users/42
```

`@ApplicationPath` is also respected and prepended to `@Path`.
Set `REST_CONTEXT_PATH` when the application has a public deployment prefix. For example, a context path of `/service` and an application path of `/api` expose resources under `/service/api`.

Set `REST_APPLICATION_CLASS` to register an explicit Jakarta REST `Application` and `REST_APPLICATION_PATH` to choose its mount path. The application supplies its resource classes and singletons.

Register an `ExceptionMapper<E>` with the application to customize routing errors and exceptions from resources. Include the mapper in `Application.getClasses()` or `Application.getSingletons()` when the application supplies an explicit registration list. Implicit discovery uses `@Provider` in the same deployment. Guiced selects the closest exception type, then the lowest `@Priority` value among mappers for that type.

Application `ContainerResponseFilter` providers run before Guiced serializes the entity and writes the response, including responses from exception mappers. Response filters run in descending `@Priority` order.

Inject `@Context UriInfo` into a resource field, a resource method parameter, or a response-filter field to read the active request URI. On JPMS, open packages with injected fields to `com.guicedee.rest` so Guiced can initialize them.

The same injection (resource fields and method parameters) supplies `@Context SecurityContext`, `Request` (variant selection with `Vary`, and `evaluatePreconditions` for `If-Match`, `If-None-Match`, `If-Modified-Since` and `If-Unmodified-Since`), `HttpHeaders` (case-insensitive request headers, acceptable media types and languages, cookies), `ResourceInfo` and `Application`. These are thread-bound proxies, so they are safe in singleton resources.

`UriInfo` reports matched URI paths relative to the application and the matched resource instances in reverse matching order. The URI list includes matrix parameters, and `getMatchedURIs(false)` preserves path encoding.

Guiced supplies the Jakarta REST runtime delegate, including URI and link builders. REST resources run on Vert.x. Add `com.guicedee:rest-client` for outbound HTTP through Guiced’s injectable Vert.x client. An application using the Jakarta REST `ClientBuilder` API supplies its chosen provider.

### Opting a JSON entity into JSON-B

To opt in to JSON-B, add a JSON-B implementation and register a `ContextResolver<Jsonb>` with the Jakarta REST application. Applications that discover resources implicitly can annotate the resolver with `@Provider` in the same deployment. Applications with explicit registrations include the resolver in `Application.getClasses()` or `Application.getSingletons()`. Guice creates registered provider classes.

`@Produces` on the resolver narrows the media types it handles. Return a `Jsonb` context for each entity class that should use JSON-B. If no applicable resolver supplies a context, Guiced uses Jackson. On JPMS, declare `requires jakarta.json.bind` in the application and open entity packages to the provider when it needs reflective access.

Path parameters use Jakarta REST `{param}` syntax — they are automatically converted to Vert.x `:param` style at registration time.

Within each resource, routes with more literal path characters register first. A
literal `/buckets` route therefore wins over `/{resource}` regardless of reflection order.

## 🔧 Parameter Binding

| Annotation | Source | Example |
|---|---|---|
| `@PathParam` | URL path segment | `@PathParam("id") Long id` |
| `@QueryParam` | Query string | `@QueryParam("page") int page` |
| `@HeaderParam` | HTTP header | `@HeaderParam("Authorization") String auth` |
| `@CookieParam` | Cookie value | `@CookieParam("session") String session` |
| `@FormParam` | Form field | `@FormParam("username") String user` |
| `@MatrixParam` | Matrix parameter | `@MatrixParam("color") String color` |
| `@BeanParam` | Composite bean | `@BeanParam SearchCriteria criteria` |
| *(none)* | Request body | Deserialized via Jackson |

Parameter annotations bind on method parameters, on resource fields and setters, on the parameters of a public resource constructor and inside `@BeanParam` beans. A resource with parameter fields, setters or a parameter constructor must not be a singleton, because it is bound for every request. `@Encoded` keeps the raw value, `PathSegment` receives a path parameter with its matrix parameters, and a path variable that occurs more than once binds to a `List`.

A value that cannot be converted fails the request with `404` for path, query and matrix parameters and `400` for header, cookie and form parameters. A `WebApplicationException` raised by a `valueOf`, `fromString` or constructor conversion is returned as it is.

`@DefaultValue` supplies a typed value when a bound parameter is absent. For example,
`@QueryParam("limit") @DefaultValue("50") int limit` uses 50 when the query omits
`limit`; a supplied value takes precedence and an invalid supplied number still fails.

### Type conversion

All primitive types, boxed types, enums, `UUID`, `BigDecimal`, `BigInteger`, `LocalDate`, `LocalDateTime`, `LocalTime`, `OffsetDateTime`, `ZonedDateTime`, and `Instant` are converted automatically from string values.

For unknown types, the JAX-RS §3.2 fallback chain applies:

1. `static valueOf(String)`
2. `static fromString(String)`
3. Single-`String` constructor

Complex body parameters are deserialized using the configured Jackson `ObjectMapper` (bound as `DefaultObjectMapper` in Guice).

### `RoutingContext` injection

If a method parameter is typed as `RoutingContext`, the current Vert.x routing context is injected directly:

```java
@POST
@Path("/upload")
public String upload(RoutingContext ctx) {
    return ctx.fileUploads().toString();
}
```

## ⚡ Reactive & Blocking

Methods returning `Uni<T>` or `Future<T>` are treated as **non-blocking** and run on the event loop:

```java
@GET
@Path("/reactive")
public Uni<List<Item>> listItems() {
    return itemRepository.listAll();
}
```

All other methods are treated as **blocking** and dispatched via `vertx.executeBlocking()`:

```java
@GET
@Path("/blocking")
public List<Item> listItemsBlocking() {
    return itemRepository.listAllSync();
}
```

This is the default and needs no configuration. A blocking method runs on a Vert.x worker thread (`ordered=false`, so a slow request does not queue the next one), which means it may block, for example to call back into its own server. The request scope (`CallScoper` and `CallScopeProperties`), `RoutingContext` and `HttpServerRequest` injection, the telemetry span, `@Context SecurityContext` and exception mappers all apply on the worker thread exactly as they do on the event loop.

### Dispatch override

The system property `guicedee.rest.blocking` (or the environment variable `GUICEDEE_REST_BLOCKING`) is an explicit override and is not needed normally:

| Value | Behavior |
|---|---|
| not set, `worker` or `true` | Dispatch by return type: `Uni`/`Future` methods on the event loop, all other methods on a worker thread |
| `event-loop` | Run every method on the event loop, including blocking ones |

Any other value is ignored and the default applies. The system property takes precedence over the environment variable.

### `@Verticle` worker pools

If the resource class belongs to a package annotated with `@Verticle` that defines a named worker pool, blocking work is dispatched to that pool instead of the default:

```java
@Verticle(workerPoolName = "rest-pool", workerPoolSize = 16, worker = true)
package com.example.api;
```

All `@Verticle` are named, although their name goes into `workerPoolName`.

## 📤 Response Handling

### Content type

The `@Produces` annotation, or the negotiated `Accept` type, determines the response `Content-Type`. When neither settles it, text, numbers and booleans are written as `text/plain`, `byte[]`, streams, `StreamingOutput` and files as `application/octet-stream`, and everything else as `application/json`.

### Response types

| Return type | Behavior |
|---|---|
| `null` / `void` | 204 No Content |
| `String` (text/plain) | Written as UTF-8 text |
| `InputStream`, `StreamingOutput`, `File` | Written as bytes |
| Any object (JSON) | Serialized via `Json.encodeToBuffer()` (Jackson) |
| `byte[]` | Written directly as `application/octet-stream` |
| `jakarta.ws.rs.core.Response` | Status, headers, and entity are applied directly |
| `Uni<T>` | Subscribed per-request; cancelled on client disconnect |
| `Future<T>` | Completed per-request; discarded on client disconnect |

### JAX-RS `Response` builder

Return a `Response` for full control:

```java
@POST
@Path("/items")
@Produces(MediaType.APPLICATION_JSON)
public Response createItem(Item item) {
    Item created = itemService.create(item);
    return Response.status(201)
                   .header("Location", "/items/" + created.getId())
                   .entity(created)
                   .build();
}
```

## 🔒 Security

### Jakarta security annotations

| Annotation | Effect |
|---|---|
| `@RolesAllowed("admin")` | Requires authentication + role check |
| `@PermitAll` | No authentication required |
| `@DenyAll` | Always returns 403 |

Annotations are checked at **method level first**, then **class level**.

```java
@Path("/admin")
@RolesAllowed("admin")
public class AdminResource {

    @GET
    @Path("/dashboard")
    public String dashboard() {
        return "admin-only";
    }

    @GET
    @Path("/public")
    @PermitAll
    public String publicEndpoint() {
        return "everyone";
    }
}
```

### Pluggable authentication & authorization

Register a default `AuthenticationHandler` and/or `AuthorizationProvider`:

```java
SecurityHandler.setDefaultAuthenticationHandler(myAuthHandler);
SecurityHandler.setDefaultAuthorizationProvider(myAuthProvider);
```

When a secured endpoint is hit:
1. If no authenticated user is present → **401 Unauthorized**
2. If the user doesn't have the required role → **403 Forbidden**

## 🌐 CORS

### `@Cors` annotation

Declare a shared policy on the resource package in `package-info.java`, or annotate a resource class. A method with its own `@Path` can override that policy. The first annotation wins in this order — method path, resource class, exact resource package, Jakarta REST application class, verticle. Methods sharing a path share its CORS policy.

```java
@Cors(allowedOrigins = "https://app.example.com")
package com.example.orders;

import com.guicedee.rest.services.Cors;
```

Package support starts in `2.8.0`. Subpackages do not inherit the annotation. Each override supplies a complete policy, so omitted attributes use the annotation defaults.

In this example, the storefront can submit orders. Only the reporting site can read the summary across origins.

```java
import com.guicedee.rest.services.Cors;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;

@Path("/api/orders")
@Cors(
    allowedOrigins = "https://app.example.com",
    allowedMethods = {"POST", "OPTIONS"}
)
public class OrderResource {
    @POST
    public void submit(String order) { /* Save the order */ }

    @GET
    @Path("summary")
    @Cors(allowedOrigins = "https://reports.example.com",
          allowedMethods = {"GET", "OPTIONS"},
          allowCredentials = false)
    public String summary() {
        return "12 orders";
    }
}
```

When upgrading, check preflight and ordinary requests for paths with method overrides. A broader resource policy no longer runs after the method policy. Using `@Cors(enabled = false)` on a method disables CORS handling for its path unless `REST_CORS_ENABLED` overrides it.

| Attribute | Default | Purpose |
|---|---|---|
| `allowedOrigins` | `*` | Allowed origin patterns |
| `allowedMethods` | `GET, POST, PUT, DELETE, PATCH, OPTIONS` | Allowed HTTP methods |
| `allowedHeaders` | Common REST headers | Allowed request headers |
| `allowCredentials` | `true` | Whether credentials are allowed |
| `maxAgeSeconds` | `3600` | Preflight cache duration |
| `enabled` | `true` | Enable/disable CORS |

### Environment variable overrides

All `@Cors` attributes can be overridden without code changes:

| Variable | Purpose |
|---|---|
| `REST_CORS_ENABLED` | Enable/disable CORS globally |
| `REST_CORS_ALLOWED_ORIGINS` | Override allowed origins |
| `REST_CORS_ALLOWED_METHODS` | Override allowed methods |
| `REST_CORS_ALLOWED_HEADERS` | Override allowed headers |
| `REST_CORS_ALLOW_CREDENTIALS` | Override credentials flag |
| `REST_CORS_MAX_AGE` | Override max age seconds |

## ❌ Exception Handling

### Built-in status mapping

| Exception | Status |
|---|---|
| `IllegalArgumentException` | 400 |
| `IllegalStateException` | 400 |
| `SecurityException` | 403 |
| `NoResultException` (JPA) | 404 |
| `WebApplicationException` | Uses embedded status |
| `NullPointerException` | 500 |
| Other `RuntimeException` | 500 |

### `ExceptionMapper` SPI

Register custom exception mappers via `ServiceLoader` / JPMS `provides`:

```java
public class CustomExceptionMapper implements ExceptionMapper<CustomException> {
    @Override
    public Response toResponse(CustomException e) {
        return Response.status(422)
                       .entity(Map.of("error", e.getMessage()))
                       .build();
    }
}
```

```java
module my.app {
    provides jakarta.ws.rs.ext.ExceptionMapper
        with my.app.CustomExceptionMapper;
}
```

### Cause-chain traversal

When an exception yields a generic 500 status, `ExceptionStatusMapper` walks the cause chain to find a more specific mapping — for example, a `NoResultException` wrapped inside a `CompletionException` still maps to 404.

## 🧩 Providers, Filters and Interceptors

Every provider is resolved once per application, when the routes are registered. The per-route filter, interceptor and `DynamicFeature` results are held in arrays on the route, so a request does no provider discovery, reflection or sorting. Entity providers are selected by an ordered candidate list that is cached by entity type, generic type and media type. Only the `isReadable` and `isWriteable` checks run per request, because providers are allowed to decide from the annotations and state they are given. A route with no application readers, writers or interceptors uses the same direct path as before.

| Provider | Behavior |
|---|---|
| `MessageBodyReader` / `MessageBodyWriter` | Application providers are consulted first, ordered by `@Consumes` / `@Produces` and `@Priority`. The standard providers follow: `String`, `byte[]`, `InputStream`, `Reader`, `File`, `StreamingOutput`, form `MultivaluedMap`, primitives and numbers, `Source` and, with `jakarta.activation` on the path, `DataSource`. Anything else is rendered with Jackson 3, or JSON-B once a JSON-B implementation is registered |
| `ReaderInterceptor` / `WriterInterceptor` | Run around entity reading and writing, in ascending `@Priority` order, and may replace the stream or the media type |
| `ContainerRequestFilter` | Post-matching filters run before parameter extraction in ascending `@Priority` order. `@PreMatching` filters run first, on a worker thread, and may change the method or URI, after which the route is matched again. `abortWith` writes the response and skips the resource |
| `ContainerResponseFilter` | Runs in descending `@Priority` order and also sees responses from exception mappers |
| `@NameBinding` | Filters and interceptors bound by name apply to the application, class or method that carries the binding annotation |
| `DynamicFeature` / `Feature` | Configured once per resource method when the route is registered, and can add filters and interceptors for that method only. Both are found in the application registrations, with `@Provider`, or through `META-INF/services` |
| `ParamConverterProvider` | Converts query, path, header, cookie, matrix and form parameters, ahead of the `valueOf`, `fromString` and constructor fallbacks |
| `ExceptionMapper`, `ContextResolver` | Selected by closest type and `@Priority` |
| `Providers`, `Configuration`, `ResourceContext`, `Sse` | Injectable with `@Context` into fields, method parameters and public constructors |

Server-Sent Events are supported. Declare `@Context SseEventSink` and `@Context Sse` on a method that produces `text/event-stream`. Events are written as chunked output, and `Sse.newBroadcaster()` fans an event out to many sinks. `SeBootstrap` is intentionally unsupported: Guiced REST is started by the Vert.x web server, not by a bootstrap provider. This is recorded as an applicability exclusion in the MicroProfile TCK matrix.

Provider classes are created by Guice, or through a public constructor whose parameters are all `@Context` types. A `multipart/form-data` request is parsed by the Guiced web server's body handler into form attributes and uploads, which `@FormParam` and `@BeanParam` parameters read. When the selected method instead takes the entity, as a `String`, `byte[]`, `InputStream`, `Reader`, `File` or `DataSource`, and declares no form parameters, the raw multipart body is kept and handed to the entity provider. That body is held in memory, where the parsed uploads of the web server go to disk, so these requests are read by a body handler of their own, limited to 10 MiB by default. Set `guicedee.rest.multipart.entity.limit` (system property or environment variable, in bytes) to raise or lower the limit; a larger body is refused with `413`. The web server's `VERTX_MAX_BODY_SIZE` (500 MiB by default) still applies to every other request, and a method that declares form parameters keeps streaming its uploads to disk under that limit. Jakarta REST defines no multipart parsing. Provider code does not change the dispatch rules above. Pre-matching filters run on a worker thread so a blocking filter never stalls the event loop.

## 🔌 SPI & Extension Points

| SPI | Purpose |
|---|---|
| `VertxRouterConfigurator` | Customize the Vert.x `RouterConfig` (CORS, logging, etc.) |
| `VertxHttpServerConfigurator` | Customize the Vert.x `HttpServer` |
| `VertxHttpServerOptionsConfigurator` | Customize `HttpServerOptions` |
| `jakarta.ws.rs.ext.ExceptionMapper` | Map exceptions to HTTP responses |
| `RestInterceptor` | Hook into request start/end lifecycle |
| `IGuiceConfigurator` | Configure classpath scanning |
| `IGuiceModule` | Contribute Guice bindings |
| `IGuicePreStartup` | Run logic before route registration |

## 💉 Dependency Injection

Resource classes are obtained via `IGuiceContext.get(Class)`, so standard Guice injection works:

```java
@Path("/orders")
public class OrderResource {

    private final OrderService orderService;

    @Inject
    public OrderResource(OrderService orderService) {
        this.orderService = orderService;
    }

    @GET
    @Path("/{id}")
    @Produces(MediaType.APPLICATION_JSON)
    public Order getOrder(@PathParam("id") Long id) {
        return orderService.findById(id);
    }
}
```

Guiced REST uses Guice only. There is no CDI container in this module, and CDI-specific behavior such as `beans.xml` discovery, `@RequestScoped` resources and CDI constructor injection belongs to the GuicedEE CDI module and the CDI bridge in the MicroProfile TCK lane, not here. Resources and providers behave the same with or without the CDI module on the path.

## 🗺️ Module Graph

```mermaid
flowchart LR
    com_guicedee_rest["com.guicedee.rest"]
    com_guicedee_rest --> com_guicedee_vertx_web["com.guicedee.vertx.web<br/>Vert.x Web + Router SPI"]
    com_guicedee_rest --> com_guicedee_client["com.guicedee.client<br/>Guiced SPI contracts"]
    com_guicedee_rest --> io_vertx_auth_common["io.vertx.auth.common<br/>Vert.x auth"]
    com_guicedee_rest --> jakarta_ws_rs["jakarta.ws.rs<br/>Jakarta REST API"]
    com_guicedee_rest --> jakarta_annotation["jakarta.annotation<br/>Jakarta security annotations"]
    com_guicedee_rest --> org_slf4j["org.slf4j<br/>logging"]
```

## 🧩 JPMS

Module name: **`com.guicedee.rest`**

The module:
- **exports** `com.guicedee.guicedservlets.rest.services`, `com.guicedee.guicedservlets.rest.pathing`, `com.guicedee.guicedservlets.rest.implementations`
- **provides** `IGuiceConfigurator`, `IGuicePreStartup`, `IGuiceModule`, `IPackageRejectListScanner`, `VertxRouterConfigurator`, `VertxHttpServerConfigurator`
- **uses** `VertxRouterConfigurator`, `VertxHttpServerConfigurator`, `VertxHttpServerOptionsConfigurator`, `ExceptionMapper`, `RestInterceptor`

## 🏗️ Key Classes

| Class | Package | Role |
|---|---|---|
| `OperationRegistry` | `pathing` | Discovers `@Path` classes and registers Vert.x routes |
| `JakartaWsScanner` | `pathing` | ClassGraph-based scanner for Jakarta REST resources |
| `PathHandler` | `pathing` | Resolves `@ApplicationPath` + `@Path` into full route paths |
| `HttpMethodHandler` | `pathing` | Maps Jakarta HTTP annotations to Vert.x `HttpMethod` |
| `ParameterExtractor` | `pathing` | Extracts and converts method parameters from the request |
| `ResponseHandler` | `pathing` | Converts method results (sync, `Uni`, `Future`, `Response`) into HTTP responses |
| `ProviderRegistry` | `pathing` | Per-application registry of entity providers, converters, filters, interceptors and features; implements `Providers` and precomputes the per-route chains |
| `StandardProviders` | `pathing` | Built-in entity readers and writers consulted after the application providers |
| `EntityInterceptors` | `pathing` | Reader and writer interceptor chains around the entity providers |
| `RequestFilters` | `pathing` | Runs pre-matching and post-matching request filters and applies `abortWith` |
| `ServerSentEvents` | `pathing` | `Sse`, `SseEventSink` and broadcaster implementation |
| `EventLoopHandler` | `pathing` | Dispatches blocking vs. reactive methods to the correct thread |
| `SecurityHandler` | `pathing` | Evaluates `@RolesAllowed`, `@PermitAll`, `@DenyAll` |
| `ExceptionStatusMapper` | `pathing` | Maps exceptions to HTTP status codes |
| `CorsHandlerConfigurator` | `implementations` | Configures Vert.x CORS handlers from `@Cors` and env vars |
| `GuicedRestRouterConfigurator` | `implementations` | Wires logging and CORS onto the router |
| `GuicedRestHttpServerConfigurator` | `implementations` | HTTP server-level customizations |
| `RestServiceScannerConfig` | `implementations` | Enables rich ClassGraph scanning for REST discovery |
| `RestModule` | `implementations` | Guice module for REST bindings |
| `GuiceRestInjectionProvider` | `services` | Provides Guice-backed resource instances |
| `GuicedRestPreStartup` | `services` | Pre-startup lifecycle hook |
| `RestInterceptor` | `services` | SPI for request start/end interception |
| `Cors` | `services` | Annotation for CORS configuration |

## 🤝 Contributing

Issues and pull requests are welcome — please add tests for new parameter types, response writers, or security features.

## 📄 License

[Apache 2.0](https://www.apache.org/licenses/LICENSE-2.0)
