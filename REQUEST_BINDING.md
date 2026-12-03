# Request binding and consumed media types

`ParameterExtractor` applies `@DefaultValue` first, then Java defaults for absent primitive arguments. Missing boxed/reference arguments remain null. Present malformed values still fail conversion; they are not replaced with defaults.

`OperationRegistry` compiles the method's `@Consumes` contract at route registration, falling back to the resource-class annotation or `*/*`. After authentication/authorization, requests with an incompatible entity receive 415 before parameter conversion or resource invocation. Matching supports wildcards, multiple/comma-separated values and case-insensitive media types; charset parameters do not change compatibility. An entity with no Content-Type defaults to application/octet-stream. Bodyless requests are not rejected by class-level `@Consumes`.

This enforces the contract on the selected resource method; it does not add overload selection for different methods sharing the same HTTP method and path, which the registry currently deduplicates.

`ParameterDefaultsTest` covers primitives, nullable wrappers, annotation precedence, supported parameter sources and malformed values. `ConsumesIntegrationTest` exercises the registered HTTP routes and proves rejection occurs before conversion/invocation. The benchmark's original assertions remain unchanged.

Reference: [Jakarta REST @Consumes](https://jakarta.ee/specifications/restful-ws/4.0/apidocs/jakarta.ws.rs/jakarta/ws/rs/Consumes.html).
