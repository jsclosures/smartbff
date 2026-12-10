# AppBff User Guide

This guide explains how to configure, run, and call `AppBff` in front of
Lucidworks Fusion or Apache SOLR. The BFF validates request methods, URL paths,
query parameters, and selected client headers before forwarding requests. It
returns upstream response bodies as bytes without parsing or rewriting them.

## Requirements

- Java 17
- Maven 3.8 or newer
- A Fusion/SOLR endpoint reachable from the machine running the BFF

## 1. Configure the upstream URL

`TARGET_URL` is the upstream base URL. The BFF appends the client-requested path
to it.

For example, configure:

```text
TARGET_URL=http://localhost:8983/solr/easy
```

Then a client request to `/select` is sent upstream to:

```text
http://localhost:8983/solr/easy/select
```

Do not put the port or URL path in `TARGET_HOST`. When using the separate
`TARGET_HOST` settings instead of `TARGET_URL`, set the host, port, and base path
individually:

```text
TARGET_SCHEME=http
TARGET_HOST=localhost
TARGET_PORT=8983
TARGET_BASE_PATH=/solr/easy
```

`TARGET_URL` is preferred for local setup. JVM system properties
`-Dtarget.url.file` and `-Dtarget.url` take precedence over the `TARGET_URL`
environment variable.

## 2. Set the request policy

`allowed.json` is read from the process working directory by default. Run the
BFF from `java-reverse-proxy/`, or set `BFF_ALLOWED_FILE` to the file's path.
The BFF stops at startup if the file is missing or invalid.

The main policy settings are:

| Setting | Purpose |
| --- | --- |
| `allowedMethods` | Methods the BFF accepts. The default is `GET`, `POST`, `DELETE`, and `OPTIONS`. |
| `allowedPathPrefixes` | Client-facing path prefixes allowed to reach the target. The default is `["/select"]`; an empty array disables path filtering. |
| `forwardedRequestHeaders` | Client headers copied to the target. The default includes `Accept`, `Content-Type`, conditional cache headers, `Origin`, and `User-Agent`. |
| `requestLimits` | Maximum query-string bytes, parameter count, and value length. |
| `parameters` | Query parameter allowlist, types, length limits, accepted values, and numeric limits. |
| `cors` | Browser origins, methods, headers, credentials, exposed headers, and preflight cache duration. |

Path prefixes are case-sensitive and match at path-segment boundaries. For
example, `/select` permits `/select` and `/select/facet`, but not `/selective`.
`/healthz` and `/healthcheck` are local health endpoints and remain available
even when they are outside the configured prefixes.

`forwardedRequestHeaders` is not the same as `cors.allowHeaders`.
`cors.allowHeaders` controls browser preflight responses. The forwarded-header
list controls which client-supplied headers actually reach Fusion/SOLR. An empty
`forwardedRequestHeaders` array sends no client-supplied headers; proxy-generated
`X-Forwarded-*` and `Via` headers are still added. Hop-by-hop headers, `Host`,
and `Content-Length` cannot be allowlisted. Add `authorization` only if client
credentials should be sent upstream. If target Basic Auth is configured, the
BFF's configured credential takes precedence.

Edit `allowed.json` to change the policy. Restart a local BFF process after
editing it. The Docker image includes the file, so rebuild the image after a
change; the EKS deployment instructions are in
[`deploy/eks/README.md`](deploy/eks/README.md).

## 3. Build and run locally

From the `java-reverse-proxy/` directory, build the BFF jar:

```bash
mvn -q -Pbff package
```

For a local HTTP listener on port 8080, configure the target URL and start the
jar:

```bash
export PROXY_LISTEN_SCHEME=http
export PORT=8080
export TARGET_URL=http://localhost:8983/solr/easy
java -jar target/java-reverse-proxy-bff.jar
```

In Windows Command Prompt, use:

```cmd
set "PROXY_LISTEN_SCHEME=http"
set "PORT=8080"
set "TARGET_URL=http://localhost:8983/solr/easy"
java -jar target\java-reverse-proxy-bff.jar
```

The BFF listens over HTTPS by default. Set `PROXY_LISTEN_SCHEME=http` only for
local or otherwise trusted HTTP use. If you keep the HTTPS default, its default
port is 8443 and a local self-signed certificate is generated when no keystore
is configured.

If the upstream requires Basic Auth, use the supported
`TARGET_BASIC_AUTH_USER` and `TARGET_BASIC_AUTH_PASSWORD` settings for local
testing. Do not put real credentials in `allowed.json`, source files, or image
build arguments. For EKS, provide the upstream URL and pre-encoded Basic
credential through the mounted Kubernetes Secret described in the deployment
guide.

## 4. Send requests

Check that the BFF is running:

```bash
curl -i http://localhost:8080/healthcheck
```

Send a SOLR query through the allowed `/select` path:

```bash
curl -iG \
  --data-urlencode 'q=*:*' \
  --data-urlencode 'rows=1000' \
  http://localhost:8080/select
```

With the sample policy, the BFF inserts `start=0` when omitted and clamps
`rows=1000` to the configured maximum of 100. It then forwards the request to
`http://localhost:8983/solr/easy/select`.

For HTTPS, use the corresponding HTTPS URL and `curl -k` for the local
self-signed certificate:

```bash
curl -k -iG \
  --data-urlencode 'q=*:*' \
  --data-urlencode 'rows=10' \
  https://localhost:8443/select
```

## Request behavior

- A path outside `allowedPathPrefixes` returns HTTP 404.
- A method outside `allowedMethods` returns HTTP 405.
- An unknown query parameter or an invalid value returns HTTP 400.
- Invalid `start` or `rows` values return HTTP 400; values above their configured
  maximums are clamped when the rule uses `overflow: "clamp"`.
- Client headers not named in `forwardedRequestHeaders` are not copied to the
  target.
- POST and DELETE request bodies are forwarded unchanged. The BFF validates
  parameters in the URL query string; it does not parse or validate parameters
  embedded in request bodies.
- The upstream response status and body are forwarded. Response bodies are not
  parsed; hop-by-hop headers are filtered and BFF CORS settings control
  browser-facing CORS headers.

The sample CORS configuration allows every origin for convenience. Before
production use, change `cors.allowOrigins` to the exact browser origins that
should be allowed. `cors.allowMethods` controls preflight advertisement and
must remain a subset of `allowedMethods`.

## Docker and EKS

For Docker build/run commands, see the
[Local Docker test section in README](README.md#local-docker-test). For an EKS
deployment, see [`deploy/eks/README.md`](deploy/eks/README.md).
