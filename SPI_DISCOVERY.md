# REST discovery through SPI

REST supports `GUICEDEE_DISCOVERY_MODE=spi`. Register every concrete top-level resource class through the client SPI:

```java
public class ApplicationIndex implements IGuiceDiscovery<ApplicationIndex> {
    public Collection<Class<?>> classes() {
        return List.of(OrderResource.class, CustomerResource.class, ApplicationOptions.class);
    }
}
```

Register `ApplicationIndex` with both `provides com.guicedee.client.services.IGuiceDiscovery with my.app.ApplicationIndex;` in `module-info.java` and `META-INF/services/com.guicedee.client.services.IGuiceDiscovery` on the classpath. Keep the usual Guice/lifecycle service registrations. Open resource packages to `com.google.guice` and `com.guicedee.rest`; open DTO packages to `tools.jackson.databind`.

The REST adapter uses registrations for `@Path` and `@ApplicationPath`, deduplicates classes bearing both annotations, and preserves the existing exclusion of abstract/interface/nested resource classes. Public inherited HTTP methods continue to work. Router setup, request handling and CORS consult the same discovery path. A package filter matches the exact package and its descendants, not a similarly named sibling. The existing explicit `ScanResult` helper overloads remain available to scanner clients.

Register classes carrying `@Telemetry` or `@TelemetryOptions` if using annotation-driven telemetry configuration. REST's telemetry integration uses the same discovery SPI and does not force ClassGraph in SPI mode.

`scan` remains the compatibility default. In that mode explicit registrations supplement ClassGraph results. Registering a package alone supplies its package annotations; it does not enumerate resource classes. Unlisted resources are intentionally absent in SPI mode.

The inject benchmark's `verify-integration-spi.ps1` exercises managed HTTP readiness, JSON request/response handling, inherited routes, CORS and Hibernate Reactive transactions against an isolated PostgreSQL container on both JPMS and classpath.
