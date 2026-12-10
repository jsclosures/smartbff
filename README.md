# Java Reverse Proxy

A thin reverse proxy that sits in front of a **Lucidworks Fusion** or **Apache SOLR**
backend. It inspects and rewrites request query parameters before forwarding the
request upstream, then streams the upstream response back to the caller.

The proxy listens over **HTTPS by default** (HTTP is opt-in) and is configured
entirely through **environment variables** — nothing is hard-coded.

## What it does

- **Reverse proxies** any path/method to the configured Fusion/SOLR target.
- **Inspects and rewrites `start` / `rows`** (SOLR/Fusion paging parameters):
  - injects defaults when absent,
  - rejects non-numeric / negative values with `HTTP 400` (configurable),
  - clamps `rows` (and optionally `start`) to safe maximums so a client cannot
    request an unbounded result window.
- **Forwards request/response headers** (minus hop-by-hop headers) and adds
  standard reverse-proxy headers so the backend sees the client. `AppBff`
  restricts client-supplied request headers to `forwardedRequestHeaders` in
  `allowed.json`:
  - `X-Forwarded-For` — the originating client IP, chained onto any value the
    client already sent (e.g. `203.0.113.9, 198.51.100.7`),
  - `X-Real-IP` — the immediate client IP,
  - `X-Forwarded-Proto` / `X-Forwarded-Host` / `X-Forwarded-Port` — the scheme,
    host and port the client used (preserved if already supplied upstream),
  - `Via` — identifies this proxy hop.
- **Proxies all HTTP verbs** (GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS, …)
  with request bodies forwarded for the methods that carry them. Individual verbs
  can be turned off via `PROXY_DISABLED_METHODS` (disabled verbs return `405`).
- **CORS support** (enabled by default): answers `OPTIONS` preflight requests
  locally and adds the `Access-Control-*` headers to responses, with a
  configurable origin allowlist, methods, headers, credentials and max-age.
- **HTTPS by default**, generating a self-signed certificate for development when
  no keystore is supplied.
- Optional **Basic Auth** injection toward the upstream and **TLS trust** options
  for HTTPS backends with self-signed certificates.

## Build & run

```bash
mvn -q package
java -jar target/java-reverse-proxy.jar
```

Copy `.env.example` to `.env` and export the values (or set them in your
environment / Replit Secrets) before running.

A local health check is served at `/healthz` and `/healthcheck` (handled by the
proxy itself, not forwarded upstream).

### BFF-style variant

The alternate `AppBff` entry point loads its method and path allowlists, CORS
policy, and query validation rules from `allowed.json` before starting. The JSON file defines request-wide limits and
each allowed parameter's type, maximum length, numeric bounds, accepted values,
and whether it can repeat. Unknown parameters, malformed names, duplicate
single-value parameters, control characters, and invalid values are rejected
with HTTP 400. Larger valid `start` and `rows` values are clamped to their JSON
maximums before forwarding. Repeated `fq`, `facet.field`, and `facet.query`
parameters are allowed.

Edit `java-reverse-proxy/allowed.json` to change these rules. By default the
file is resolved from the process working directory; `BFF_ALLOWED_FILE` can
point to a different file. Invalid or missing configuration stops startup
rather than silently running without validation. Restart the BFF process after
editing the file. Parameter rules use `type` (`query`, `string`, `integer`,
`boolean`, or `enum`) and `maxLength`; integer rules also set `min`/`max`,
optional `default`, and optional `overflow`. Enum and boolean rules list
`allowedValues`, and `repeatable: true` permits multiple values for that key.

The top-level `allowedPathPrefixes` array restricts the client-facing URL paths
that can reach the target. The default `["/select"]` allows `/select` and paths
below it, but rejects `/`, `/selective`, and other unrelated paths. Matching is
case-sensitive and respects path-segment boundaries. Add more prefixes to allow
additional routes. An empty array (`"allowedPathPrefixes": []`) disables path
filtering. The local `/healthz` and `/healthcheck` endpoints remain available
regardless of this list. These are paths requested from the BFF; the request
path is appended to the upstream base path in `TARGET_URL`.

The top-level `forwardedRequestHeaders` array independently controls which
client-supplied headers are copied to Fusion/SOLR. It is separate from
`cors.allowHeaders`, which only controls browser preflight. The default forwards
`Accept`, `Content-Type`, conditional cache headers, `Origin`, and `User-Agent`.
An empty array forwards no client-supplied headers; proxy-generated
`X-Forwarded-*` and `Via` headers are still added. Hop-by-hop, `Host`, and
`Content-Length` headers cannot be allowlisted. Add `authorization` only if
clients should pass their credential upstream; a configured target Basic Auth
credential takes precedence.

Build the same jar with the BFF entry point:

```bash
mvn -Pbff package
java -jar target/java-reverse-proxy-bff.jar
```

The BFF profile writes a separate jar, so the standard `java-reverse-proxy.jar`
continues to use `App`. The BFF forwards only methods listed in the top-level
`allowedMethods` array; the default is `GET`, `POST`, `DELETE`, and `OPTIONS`.
`OPTIONS` preflight requests are handled locally when CORS is enabled.

In BFF mode, CORS is loaded from `allowed.json`; the `CORS_*` environment
variables apply only to the standard `App` entry point. The top-level
`allowedMethods` array controls methods the BFF actually accepts. The `cors`
object's `allowMethods` array is a separate browser preflight advertisement and
must be a subset of `allowedMethods`. The `cors` object
supports `enabled`, `allowOrigins`, `allowMethods`, `allowHeaders`,
`exposeHeaders`, `allowCredentials`, and `maxAgeSeconds`. Origins and header or
method allowlists are JSON arrays; use `["*"]` for a wildcard. Credentialed CORS
requires explicit origins. For production, replace the default wildcard origin
with the exact web-app origins that should be allowed.

The default method allowlist is `GET`, `POST`, `DELETE`, and `OPTIONS`. The
default CORS configuration advertises those methods, reflects requested headers,
does not allow credentials, and caches preflight for 3600 seconds.
`PROXY_DISABLED_METHODS` can further restrict the method list and removes
disabled verbs from the preflight advertisement.

### AppBff user guide

For an end-user walkthrough covering local setup, requests, policy settings,
response behavior, Docker, and EKS, see [`USER_GUIDE.md`](USER_GUIDE.md).

### Local Docker test

The repository Dockerfile builds the BFF variant and includes `allowed.json`.
From the `java-reverse-proxy/` directory, build the image:

```bash
docker build -t appbff:local .
```

Run it on port 8080 and point it at a Fusion/SOLR instance running on your host.
On Linux, add the host-gateway mapping; Docker Desktop users can usually omit
that option:

```bash
docker run --rm --name appbff-local \
  --add-host=host.docker.internal:host-gateway \
  -p 8080:8080 \
  -e TARGET_URL=http://host.docker.internal:8983/solr/mycollection \
  -v "$PWD/allowed.json:/app/allowed.json:ro" \
  appbff:local
```

Make sure the target service is reachable from Docker (including host firewall
rules); a service bound only to the host's loopback interface may not be
reachable. If the target is another container, put both containers on the same
Docker network and set `TARGET_URL` to that container's network name instead.
The optional bind mount lets you test edits to `allowed.json`; restart the BFF
container after changing the file because it is loaded at startup.

In another terminal, check health and make a sample SOLR request:

```bash
curl -i http://localhost:8080/healthcheck
curl -iG \
  --data-urlencode 'q=*:*' \
  --data-urlencode 'rows=1000' \
  http://localhost:8080/select
```

The second request demonstrates the configured `rows` maximum being enforced.
The request path is allowed by the default prefix and is appended to
`TARGET_URL`; set `TARGET_URL` to include the collection base path, for example
`http://host.docker.internal:8983/solr/mycollection`. The parameters must match
the `allowed.json` allowlist. Use Ctrl+C to stop the foreground container. For a
backend that requires Basic Auth, pass `TARGET_BASIC_AUTH_USER` and
`TARGET_BASIC_AUTH_PASSWORD` from your local secret manager; do not put real
credentials in the image or commit them.

The EKS deployment sets the JVM system properties `target.url.file` and
`target.authkey.file` to mounted secret-file paths. The target URL file contains
the upstream URL; the authkey file contains a pre-encoded Base64
`username:password` value (without the `Basic ` prefix). These file-based
properties are used by the EKS deployment; `target.url.file` takes precedence
over `TARGET_URL`. The authkey file cannot be combined with the legacy Basic
Auth environment variables. See `deploy/eks/README.md` for the
vault-to-Kubernetes Secret contract.

### Example

```bash
# Proxy listens on https://localhost:8443 and forwards to http://localhost:8983
export TARGET_URL=http://localhost:8983
export PROXY_LISTEN_PORT=8443
java -jar target/java-reverse-proxy.jar

# rows above the max is clamped, missing start/rows are defaulted:
curl -k "https://localhost:8443/solr/mycollection/select?q=*:*&rows=9999"
```

## Configuration (environment variables)

| Variable | Default | Description |
| --- | --- | --- |
| `PROXY_LISTEN_SCHEME` | `https` | Listener scheme: `https` or `http`. |
| `PROXY_LISTEN_HOST` | `0.0.0.0` | Listener bind address. |
| `PROXY_LISTEN_PORT` | `8443`/`8080` | Listener port. `PORT` overrides it when set. |
| `PROXY_WORKER_THREADS` | `cpu*2` (min 8) | Request handler thread pool size. |
| `TARGET_URL` | — | Absolute upstream URL, e.g. `https://fusion:8983`. |
| `TARGET_SCHEME` | `http` | Used only when `TARGET_URL` is unset. |
| `TARGET_HOST` | — | Required when `TARGET_URL` is unset. |
| `TARGET_PORT` | `443`/`80` | Used only when `TARGET_URL` is unset. |
| `TARGET_BASE_PATH` | _(empty)_ | Optional path prefix prepended to every request. |
| `TARGET_CONNECT_TIMEOUT_MS` | `10000` | Upstream connect timeout. |
| `TARGET_REQUEST_TIMEOUT_MS` | `60000` | Upstream request timeout. |
| `TARGET_TRUST_ALL` | `false` | Skip upstream TLS verification (dev only). |
| `TARGET_TRUSTSTORE_PATH` | — | Truststore to validate an HTTPS backend. |
| `TARGET_TRUSTSTORE_PASSWORD` | — | Truststore password. |
| `TARGET_BASIC_AUTH_USER` | — | Inject Basic Auth toward upstream. |
| `TARGET_BASIC_AUTH_PASSWORD` | — | Basic Auth password. |
| `FORWARDED_TRUST_CLIENT_HEADERS` | `false` | `false` = edge: overwrite `X-Forwarded-*` from the real connection (anti-spoof); `true` = behind a trusted proxy: chain `X-Forwarded-For` and keep inbound `X-Forwarded-Proto/Host/Port`. |
| `PROXY_DISABLED_METHODS` | — | Comma-separated verbs to turn off (e.g. `DELETE,PUT`); they return `405` and are dropped from the CORS `Allow-Methods`. In BFF mode, this further restricts the `allowedMethods` JSON list. |
| `CORS_ENABLED` | `true` | Standard `App` only: answer `OPTIONS` preflight locally and add `Access-Control-*` headers. BFF settings come from `allowed.json`. |
| `CORS_ALLOW_ORIGIN` | `*` | Standard `App` only: `*` or a comma-separated allowlist (exact origin is reflected). |
| `CORS_ALLOW_METHODS` | `GET,POST,PUT,PATCH,DELETE,OPTIONS,HEAD` | Standard `App` only: methods advertised on preflight. |
| `CORS_ALLOW_HEADERS` | `*` | Standard `App` only: allowed request headers; `*` reflects the preflight's requested headers. |
| `CORS_EXPOSE_HEADERS` | — | Standard `App` only: response headers exposed to the browser. |
| `CORS_ALLOW_CREDENTIALS` | `false` | Standard `App` only: when `true`, reflect the origin instead of `*` and send `Allow-Credentials`. |
| `CORS_MAX_AGE` | `3600` | Standard `App` only: preflight cache lifetime in seconds. |
| `TLS_KEYSTORE_PATH` | `certs/proxy-keystore.p12` | Listener keystore; generated if missing. |
| `TLS_KEYSTORE_PASSWORD` | `changeit` | Keystore/key password. |
| `TLS_KEYSTORE_TYPE` | `PKCS12` | Keystore type. |
| `TLS_CERT_CN` | `localhost` | CN/SAN for the generated self-signed cert. |
| `PARAM_START_DEFAULT` | `0` | Injected `start` when absent. |
| `PARAM_ROWS_DEFAULT` | `10` | Injected `rows` when absent. |
| `PARAM_ROWS_MAX` | `100` | Standard proxy maximum `rows` (clamped). |
| `PARAM_START_MAX` | `-1` | Standard proxy maximum `start` (`-1` = unbounded). |
| `PARAM_REJECT_INVALID` | `true` | Reject invalid values with 400; else reset to default. |
| `BFF_ALLOWED_FILE` | `allowed.json` | BFF-only path to the JSON file containing path and query allowlists, validation rules, and CORS settings. |

## Layout

```
java-reverse-proxy/
├── pom.xml
├── allowed.json
├── .env.example
└── src/main/java/com/harcor/proxy/App.java
```

`App.java` is a single self-contained class with nested helpers: `Config`
(env loading), `ParameterPolicy` (`start`/`rows` rules), `Tls` (self-signed
cert generation + SSLContext), and `ProxyHandler` (forwarding).
