# clamav-filter

Jahia OSGi module that intercepts file uploads via a servlet filter and scans them with a ClamAV daemon. Admin UI at `/jahia/administration/clamavFilter`.

## Key Facts

- **artifactId**: `clamav-filter` | **version**: `1.0.5-SNAPSHOT` | parent: `jahia-modules` `8.2.3.11`
- **Java**: builds and targets **Java 17**. The `maven.compiler.release` property alone is **not**
  enough under this parent: it sets `<release>11</release>` inside the `default-compile` /
  `default-testCompile` *execution* configs, and execution-level config beats properties. The pom
  therefore overrides both execution ids explicitly — remove that and the build silently drops to
  `-source 11` and fails on the pattern-matching `instanceof` in `ClamavFilter.sendError`.
  Consequence: the bundle is Java 17 bytecode and needs a JDK 17 Jahia; it will not load on JDK 11.
  (The SonarQube scanner needs a Java 17+ *runtime* for Maven — that is unrelated to the bytecode
  target, and does not by itself require `release=17`.)
- **Surefire**: pinned to `3.6.1` in this pom. The parent declares `2.22.2` (2019), which discovers
  **zero** JUnit 5 tests and still reports `BUILD SUCCESS` — a green build that verifies nothing.
  The `surefire.plugin.version` property says `2.22.2` in both parents and is misleading; the
  build-section declaration is what applies (8.2.1.0 declared `3.6.0-M1`). Guard: `mvn test` must
  report **204** tests, never 0. This also caps `junit-jupiter` at the 5.x line — see the pom comment.
- **OSGi import ranges**: bnd derives them from the build classpath, so a parent bump can silently
  narrow them and break resolution on older Jahia instances. The 8.2.3.2 parent brought
  commons-fileupload 1.6 and narrowed that import to `[1.6,2)`; the pom pins it back to `[1.3,2)`
  (only `ServletFileUpload.isMultipartContent()` is used, unchanged across 1.x). Diff the
  `Import-Package` header against the previous release after any parent bump.
- **Java package**: `org.jahia.community.clamav`
- **jahia-depends**: `default,graphql-dxm-provider` (graphql-dxm-provider 3.4.0)
- **No Blueprint/Spring** — pure OSGi DS (`_dsannotations` in maven-bundle-plugin); config via `ConfigurationAdmin` + `ManagedService` (PID `org.jahia.community.clamav`)

## Architecture

| Class | Role |
|-------|------|
| `ClamavFilter` | Extends Jahia `AbstractServletFilter` (order `0.5f`, matchAllUrls). The scan gate (`shouldScan`) is **deny-by-default** (SEC-418): every request carrying a body is scanned, whatever the method and declared type, unless its media type is on `SKIPPED_MEDIA_TYPES`. Multipart bodies are parsed and scanned per part; everything else is scanned whole. Scanning is deliberately **not** gated on any client-supplied parameter (a `webflowToken`-based skip was removed — it let an uploader disable scanning). Rejects oversize bodies up front via declared `Content-Length`. Wraps the request in `MultiReadHttpServletRequest`, scans every part, **forwards the wrapped request** to the chain (no TOCTOU gap), fail-closes on scanner unavailability. |
| `UploadSecurityEvents` | Posts `UPLOAD_REFUSED` on the OSGi event bus for each refused upload, with a limit for each reason. A failure of the application after a clean scan is not a refused upload. |
| `MultiReadHttpServletRequest` | `HttpServletRequestWrapper` that buffers the body once into `byte[]` for replay. Bounded by `maxBytes` constructor arg; throws `RequestTooLargeException` (extends `IOException`) when exceeded. Reserves its bytes from a shared `BufferBudget` before allocating them (a declared length is reserved up front) and throws `BufferBudgetExceededException` when the budget is full; `releaseBuffer()` gives them back. |
| `BufferBudget` | Lock-free byte budget shared by every buffered body of the filter. Its total is `ClamavConfig.getMaxBufferedBytes()`, read on each reservation. |
| `ClamavService` | OSGi service interface: `ping()` and `scan(InputStream)` |
| `ClamavServiceImpl` | Opens socket to ClamAV daemon, implements INSTREAM protocol; bounds reply reads, sanitizes log messages (CRLF strip + truncate), explicit US-ASCII/UTF-8 charsets |
| `ClamavConfig` | `ManagedService` + OSGi component; `volatile` fields; `updated()` validates **atomically** — rejects with `ConfigurationException` if port out of range, timeouts ≤0 / > `MAX_TIMEOUT_MS`, or `max_buffered_bytes` below `DEFAULT_MAX_SCAN_BYTES` |
| `ClamavConstants` | Defaults: host `localhost`, port `3310`, conn timeout `2000` ms, read timeout `20000` ms. Bounds: `MIN_PORT=1`, `MAX_PORT=65535`, `MAX_TIMEOUT_MS=300_000`, `DEFAULT_MAX_SCAN_BYTES=100 MiB`, `MAX_BASE64_INPUT_CHARS=140_000_000` |
| `Result` / `Status` | Scan result value objects; `Status`: `PASSED`, `FAILED`, `ERROR` |
| `ClamavGraphQLExtensionsProvider` | Marker `DXGraphQLExtensionsProvider` component that registers the query/mutation type extensions |
| `ClamavQueryExtension` | GraphQL queries |
| `ClamavMutationExtension` | GraphQL mutations |

## Filter response codes

| Outcome | HTTP status |
|---|---|
| Clean | passes downstream (using the wrapped request) |
| Infected (`Status.FAILED`) | `403 Forbidden` |
| Body exceeds `DEFAULT_MAX_SCAN_BYTES` | `413 Payload Too Large` |
| Shared buffer budget (`max_buffered_bytes`) full | `503 Service Unavailable` |
| `clamavService == null`, ping fails, or `Status.ERROR` | `503 Service Unavailable` (fail-closed) |
| Unexpected `IOException` / `ServletException` / `MultipartException` | `500 Internal Server Error` |

## GraphQL API

All operations are nested under a single `clamav` namespace container on `Query` and `Mutation`
(see the "hierarchical namespace" rule below). There are **no** flat `clamavXxx` root fields —
`tests/cypress/e2e/04-clamavFilter-SchemaNamespace.cy.ts` asserts they are absent, using the
`flatPing.graphql` / `flatSettings.graphql` fixtures as negative cases.

| Operation | Path | Notes |
|-----------|------|-------|
| Query | `clamav { settings }` → `{host, port, connectionTimeout, readTimeout}` | Returns config or defaults if service absent |
| Query | `clamav { ping }` → Boolean | Tests socket connection to daemon |
| Query | `clamav { scanTest(content: String!) }` → `{status, signature}` | `content` is base64-encoded; `status` values: PASSED/FAILED/ERROR/CONNECTION_FAILED |
| Mutation | `clamav { saveSettings(host, port, connectionTimeout, readTimeout) }` → Boolean | Writes via `ConfigurationAdmin`; all params optional (null → keep current). Validates inputs and returns `false` on rejection. |

```graphql
query { clamav { settings { host port connectionTimeout readTimeout } ping } }
```

Java-side mapping: `ClamavQueryExtension` / `ClamavMutationExtension` each contribute one
`@GraphQLField` named `clamav` whose **return type** (`ClamavQuery` / `ClamavMutation`) supplies the
namespace; the individual operations are `@GraphQLField` instance methods on those types.

All operations require the module-specific `clamavAdmin` permission (resolved on the JCR root node). The module ships an assignable `clamav-filter-administrator` role (`src/main/import/roles.xml`) granting only `administrationAccess` + `clamavAdmin`, so the settings/test endpoints can be delegated without granting full server `admin`.

### `clamav { saveSettings }` input validation

- `host`: non-empty, length ≤ 253, character whitelist `[A-Za-z0-9.\-:\[\]]` (rejects path separators, whitespace, scheme injection)
- `port`: within `[MIN_PORT, MAX_PORT]` (1–65535)
- `connectionTimeout` / `readTimeout`: `> 0` and `≤ MAX_TIMEOUT_MS` (300 000 ms)
- `clamav { scanTest }` rejects base64 input longer than `MAX_BASE64_INPUT_CHARS` (140 M chars)

## OSGi Configuration

File: `org.jahia.community.clamav.cfg`

| Property | Type | Default |
|---|---|---|
| `host` | String | `localhost` |
| `port` | int | `3310` |
| `connection_timeout` | int | `2000` ms |
| `read_timeout` | int | `20000` ms |
| `max_buffered_bytes` | long | `max(100 MiB, maxHeap / 4)`; must be ≥ `DEFAULT_MAX_SCAN_BYTES` |

Saved via `ConfigurationAdmin`, applied immediately (no bundle restart needed). `ClamavConfig.updated()` validates the entire dictionary before mutating any field — invalid updates are rejected wholesale via `ConfigurationException` and leave the running config untouched.

## Build

```bash
mvn clean install          # Full build
yarn build                 # Frontend only (vite build)
yarn watch                 # Frontend dev watch (vite build --watch)
yarn lint                  # ESLint
yarn test                  # Vitest unit tests (src/javascript/**/*.test.jsx)
```

- Frontend entry: `src/javascript/init.js` (the `./init` expose of `vite.config.ts`) → component under `src/javascript/ClamavFilter/`
- Built with Vite and `@jahia/vite-federation-plugin`; requires app-shell 4.1 (`app-shell=4.1` in `jahia-depends`). Yarn 4 through Corepack (`packageManager` in `package.json`)
- CSS modules use `cf_` prefix (e.g. `cf_loading`, `cf_alert--success`)
- Admin route target: `administration-server-systemHealth:10`

## Tests (Cypress Docker)

```bash
cd tests
cp .env.example .env          # fill JAHIA_IMAGE, JAHIA_LICENSE
yarn install
./ci.build.sh
./ci.startup.sh               # waits for Jahia + ClamAV, provisions module, runs Cypress
```

- Tests: `tests/cypress/e2e/01-clamavFilter.cy.ts`
- Docker Compose includes a ClamAV container; tests include ping, scan clean/infected, save settings
- `assets/provisioning.yml` installs `graphql-dxm-provider`

## Gotchas

- The scan gate is **deny-by-default** and must stay that way. `shouldScan` = "carries a body AND its media type is not on `SKIPPED_MEDIA_TYPES`". Do **not** turn it back into an allow-list of request shapes: SEC-418 is exactly that regression — the SEC-141 predicate enumerated `application/octet-stream` + `PUT`, so a `PATCH`, a case-variant `Application/OCTET-STREAM` and a `POST` declaring `application/pdf` all reached the repository unscanned (reproduced live on 8.2.3.2 and 8.2.4.0-SNAPSHOT).
- `SKIPPED_MEDIA_TYPES` (`application/json` + any `+json`, `application/x-www-form-urlencoded`, `application/graphql`, `text/x-gwt-rpc`) is the deliberate exemption list. `text/x-gwt-rpc` is there because an e2e run measured every `POST /gwt/*.gwt` answering 503 without it — that transport is jContent / Content Manager / Page Composer, so omitting it fail-closes the authoring UI whenever clamd is down. Unit tests cannot catch that class of mistake; only a real Jahia run can. It exists so a clamd outage does not fail-close Jahia's GraphQL/login traffic — every entry is a hole in the AV, so adding one needs a documented reason. `text/plain`, `application/xml` and image/document types are absent on purpose (a raw `PUT` of `text/plain` to JCR-REST is a real upload channel — `03-clamavFilter-RawBinaryUpload.cy.ts` depends on it being scanned). GraphQL *file* uploads are multipart and stay scanned.
- `mayHaveBody` treats an **unknown** `Content-Length` (`-1`) as a body unless the method is `GET`/`HEAD`. Do not key this on `Transfer-Encoding`: RFC 9113 §8.2.2 forbids that header in HTTP/2, so an h2 streamed upload has neither header and would be waved through. The empty-buffer short-circuit in `scanBody` is the backstop — it also keeps bodyless `OPTIONS`/`POST` off the daemon and out of the 503 path.
- Media types are compared case-insensitively with parameters stripped (`baseMediaType`, `Locale.ROOT`); HTTP methods are compared case-sensitively. Each RFC requires the opposite of the other — SEC-418 was partly caused by having them backwards.
- Do **not** reintroduce a skip based on a client-supplied parameter (e.g. `webflowToken`) — it is an attacker-toggleable AV bypass.
- The filter forwards the **wrapped** request to the chain — downstream code consumes the same buffered bytes that were scanned. Removing the wrapper would reopen a TOCTOU gap.
- Request bodies above `DEFAULT_MAX_SCAN_BYTES` (100 MiB) are rejected with `413` before scanning to avoid unauthenticated heap-DoS.
- All buffered bodies together stay within `max_buffered_bytes`: the filter releases each request's reservation in a `finally` after the chain returns. The daemon is pinged before a body of declared length (and before any multipart body) is buffered, and multipart bodies are buffered before parsing so a 413/503 refusal is not turned into a parse error (500).
- Scanner unreachable / `Status.ERROR` is **fail-closed** (`503`). Do not change this without a documented threat-model review.
- `clamav { scanTest }` accepts **base64** content (not raw bytes) — Cypress fixtures encode test files with `btoa()`; oversize inputs return `ERROR`.
- If `ClamavService` is null (e.g. ClamAV unreachable on activation), `clamav { ping }` returns `false` and `clamav { scanTest }` returns `CONNECTION_FAILED`.
- CSS Modules in Cypress: match with `[class*="cf_..."]`
