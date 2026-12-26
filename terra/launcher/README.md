# Terra executable applications

Add `org.pragmatica-lite:terra-launcher` and your Terra-compiled slice/resource JARs as runtime dependencies. Bind `org.pragmatica-lite:terra-maven-plugin:assemble` to `package` (the goal's default phase). See [the example POM](../examples/pom.xml). Maven resolves the candidate JARs; the blueprint selects the slices. Use a separate compilation for Terra and Aether.

Place application files under `src/main/terra/`:

```text
blueprint.toml
terra.toml                 # optional HTTP/auth and [management] settings
resources.toml             # optional deployment resource settings
slices/<encoded-artifact>.toml  # optional per-slice overrides
schema/*.sql               # optional database migrations
schema/<datasource>/*.sql
```

`terra:assemble` creates `target/<artifactId>-terra/` and attaches `<finalName>-terra.zip`. It preserves dependency JARs, checks duplicate classes and slice selection, and runs `--check` against the staged classpath. The archive includes library SHA-256 checksums. Use Java 25:

```sh
export JAVA_HOME=/path/to/jdk-25
sh bin/terra --check
sh bin/terra
```

`terra:assemble` refuses code generated from other contents of `routes.toml`, `routes-base.toml`, a subscriber's `resources.toml` or a checked migration than the project has now, also in the other modules of the project it depends on, and names the file. After a change of such a file run `mvn clean package`: Maven alone does not compile again for it. The finding `no record of the files <slice> was generated from` means that an earlier `slice-processor` compiled the slice: run `mvn clean package` once after an upgrade, and give `slice-processor` and `terra-maven-plugin` the same version.

With `-pl` or `-rf` the check also covers the modules you left out; if it names one, build that module again too. It does not see:

- the other modules, when the build starts inside a module directory: start builds in the root directory of the project;
- a left-out module whose `target` directory is missing or newer than its installed jar, because the check reads `target/classes`, not the jar;
- which of two resource directories a file comes from: the copy in `target/classes` has to match one of them;
- an old copy of a file that contains `${` or `@`, in a directory that is declared twice, once with `<filtering>`: only the copy is compared.

A build plugin that changes the copy in `target/classes` makes it differ from the project file, and the check refuses it in every build, also after `mvn clean`. So does filtering with other delimiters than `${...}` and `@...@`. Use resource filtering with these delimiters instead, or let the plugin write into a directory declared as a `<resource>`.

On Windows use `bin\terra.cmd`. Run from any directory. Termination closes admission, drains accepted HTTP work and pub-sub, and releases resources; a handler that never finishes prevents graceful shutdown.

## Configuration

Slice configuration precedence, highest first: `-Dterra.<key>` system properties, `TERRA_` environment, per-slice file, deployment `resources.toml`, the owning slice JAR's `META-INF/resources.toml` (or root `resources.toml`). Per-slice filenames are UTF-8 URL-encoded coordinates, e.g. `com.example%3Aorders%3A1.0.0.toml`. Intrinsic files from unrelated JARs are never combined. Migration configuration uses dynamic settings over deployment resources; keep it consistent with the slice database settings.

Environment path segments use **double underscores**; single underscores are literal. For example, `TERRA_DATABASE__JDBC_URL` supplies `database.jdbc_url`, and `TERRA_HTTP__PORT=8081` overrides the listener port. Supply secrets directly through environment/properties; unresolved secret placeholders are refused.

Host settings live in `terra.toml`, overridden by the same dynamic sources:

```toml
[http]
port = 8080
max_content_length = 10485760
security_mode = "api-key"  # default; also jwt or explicit none
version_mode = "path"     # or header
version_header = "API-Version"
# tls_certificate = "server.crt"  # relative to application directory
# tls_key = "server.key"          # both required for TLS

[api_keys.client]
key = "replace-through-environment"
roles = ["service"]
authorization_role = "VIEWER"  # VIEWER, OPERATOR, ADMIN
```

For example, override that credential with `TERRA_API_KEYS__CLIENT__KEY`. JWT mode uses `[jwt]` with required `jwks_url`, optional `issuer`, `audience`, `role_claim` (default `role`), `cache_ttl_seconds` (3600), `clock_skew_seconds` (30), and `auth_schemes` (default `["Bearer"]`: the `Authorization` schemes accepted in front of the token, matched case-insensitively; an empty or duplicated list fails the launch). `algorithm = "HS256"` in `[jwt]` selects shared-secret verification instead of JWKS (#2880): `secret` (`TERRA_JWT__SECRET`; at least 32 bytes, used exactly as written with no trimming; an empty or whitespace-only value fails the launch) is required, `jwks_url` is refused, and the configured mode, not the token header, picks the algorithm. **A `secret` written in `terra.toml` is plaintext on disk and in anything that copies the file; set `TERRA_JWT__SECRET` instead and keep the key out of the file.** `nbf` and `iat` in a token are enforced in every JWT mode (beyond `clock_skew_seconds`). `security_mode = "custom"` with `http.authenticator = "<name>"` selects one `HttpAuthenticatorFactory` installed through `ServiceLoader`; zero matches or two factories with the same name fail the launch naming them. Refusals follow RFC 6750: a missing credential is `401` with `WWW-Authenticate: <scheme> realm="Terra"` (the first `auth_schemes` entry under JWT, `ApiKey` under api-key mode), a refused one is `401` with `error="invalid_token"` added, and `403` (no challenge) is only a caller lacking the route role. Unknown host keys fail. `none` makes undeclared routes public but does not bypass explicitly protected route policies.

The secrets the launcher reads itself (`TERRA_JWT__SECRET`, `TERRA_API_KEYS__<NAME>__KEY`, `TERRA_HTTP__TLS_KEY`, and the `authenticator.*` settings) are not readable by the application through `ctx.config()`; an application that signs tokens uses `@Jwt JwtSigner`. Settings the application declares itself (`resources.toml`, its own `TERRA_*` settings) stay readable.

## Signing tokens from the application (`@Jwt`, #3800)

An application that issues its own tokens declares a `JwtSigner` with the `@Jwt` qualifier (the types live in `resource-api`, package `org.pragmatica.aether.resource.token`; the runtime provider is module `resource-jwt`, which the application declares like any other resource module). With `http.security_mode = "jwt"` and `[jwt] algorithm = "HS256"`, the launcher stamps a signing source built from the same `JwtConfig` its authenticator is built from, so a token the application signs verifies on this launcher's own endpoints. The signer exposes `sign(claims)` only: the application never receives the secret, the config, or any value derived from them. Any other setup (api-key, none, custom, JWKS mode, no secret, or a secret under 32 bytes) refuses the `@Jwt` resource at provision with a `SecurityError` naming signing, never a signer that fails later.

## Management endpoints (`/actuator`)

The launcher serves Spring Boot Actuator-compatible endpoints (#3651) from the `terra-management` module, under Spring's own `management.*` and `info.*` keys. They are read from `terra.toml` sections and from `TERRA_` environment names. **A default launch serves `/actuator/health` on the application listener** (and `/actuator`, the discovery document), so an application that has a slice route under `/actuator` fails startup, naming the route; move the endpoints with `management.endpoints.web.base-path`.

```toml
[management.endpoints.web.exposure]
include = ["health", "info"]   # a TOML array or a comma list "health,info"; "*" for all; default health
exclude = []                   # same forms; exclude wins over include

[management.endpoints.web]
base-path = "/actuator"        # default; a trailing slash is dropped, "" or "/" mounts at the root (needs its own management.server.port)

[management.endpoints.web.discovery]
enabled = true                 # default; the HAL document at the base path (never served at base path "/")

[management.endpoints]
enabled-by-default = true      # default; [management.endpoint.<id>] enabled = true|false overrides one endpoint

[management.endpoint.health]
show-details = "never"         # never (default) | when-authorized | always
show-components = "never"      # same values; defaults to the show-details value

[management.server]
port = 9090                    # absent: the application listener; -1: no HTTP management; 0: an ephemeral port

[management.info.env]
enabled = false                # default; true adds the [info] keys to /info

[info.app]
name = "demo"                  # free-form info.* keys, served under /info when management.info.env.enabled
```

Every key above is the whole set: an unrecognised `management.*` key, or an exposure list that is not endpoint ids or `*` (a mistyped list would otherwise expose nothing), stops the load naming the key. An id that no served endpoint has is refused too: `include` and `management.endpoint.<id>.enabled = true` accept only `health` and `info`; `exclude` and `management.endpoint.<id>.enabled = false` also accept `metrics` and `prometheus`. The metric sinks have their own keys in the same namespace: `management.prometheus.metrics.export.enabled`, `management.otlp.metrics.export.url`, `management.otlp.metrics.export.step` and `management.opentelemetry.resource-attributes.<key>`. Resource attributes without `management.otlp.metrics.export.url` load and have no effect. A base path of `/` needs a `management.server.port` other than the application's. Endpoints: `health` (with `livenessState`, `readinessState`, `ping`, `diskSpace` components and the `liveness` and `readiness` groups), `info` (`build` from `META-INF/build-info.properties` plus the `info.*` keys). `metrics` and `prometheus` exist in `terra-management` but the launcher does not serve them yet (#3868): both answer `404`, and naming either one in `include` stops the load. `health` and `info` are open; discovery needs an authenticated caller through the host's authenticator.

A separate `management.server.port` inherits the application's TLS and `max_content_length` (Spring does the same while `management.server.ssl` is unset): with `http.tls_certificate` set the management port answers https only, and discovery links read `https://`. Environment names carry no dash, so in a `management.*` key `_` reads as `-`: `TERRA_MANAGEMENT__ENDPOINTS__WEB__BASE_PATH` sets `management.endpoints.web.base-path`. `-Dterra.` properties override the environment, which overrides `terra.toml`, in whichever form each writes the key. Two forms of one key in the same source with different values stop the load. After `management.opentelemetry.resource-attributes.` a `_` stays `_`.

Differences from Spring Boot: GET only, every other method including `HEAD` answers `405` with `Allow: GET`; a JSON answer is `application/vnd.spring-boot.actuator.v3+json` unless `Accept` prefers `application/json`, and the v2 media type (and any `Accept` that admits neither) answers `406`; an unrecognised `management.*` key is refused instead of ignored; there is no `management.server.ssl`, `management.server.address` or JMX exposure.

`--check` parses the graph/configuration and migration inputs without creating resources or listeners. It cannot establish database connectivity, validate every resource factory's settings, or prove TLS key validity. Those checks happen during startup; a startup error exits nonzero. Health probes are `/__terra/health/live` and `/__terra/health/ready`.

The example archive runs Catalog and composition/cache/pub-sub fixtures without a database. The embeddable PostgreSQL proof is described in [Terra reference](../SPEC.md#database-startup).
