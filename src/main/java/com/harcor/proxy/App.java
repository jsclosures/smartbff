package com.harcor.proxy;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * Java Reverse Proxy — a thin reverse proxy in front of a Lucidworks Fusion or
 * Apache SOLR backend.
 *
 * <p>It inspects (and where appropriate, rewrites) request query parameters
 * before forwarding the request upstream, then streams the upstream response
 * back to the caller. The current parameter policy normalizes the SOLR/Fusion
 * paging parameters {@code start} and {@code rows}: it injects defaults when
 * absent, rejects non-numeric values, and clamps them to safe bounds so a
 * client cannot ask the backend for an unbounded result window.
 *
 * <p>Everything is driven by environment variables — listen scheme/host/port,
 * upstream target, TLS, upstream auth, and the parameter bounds. The listener
 * speaks HTTPS by default; when no keystore is supplied it generates a
 * self-signed certificate for local development.
 *
 * <p>Structure mirrors the single-class, nested-helper style of the reference
 * {@code com.harcor.App}:
 * <ul>
 *   <li>{@link Config}        — environment-driven configuration</li>
 *   <li>{@link ParameterPolicy} — start/rows inspection and rewriting</li>
 *   <li>{@link Tls}           — self-signed cert generation + SSLContext</li>
 *   <li>{@link ProxyHandler}  — the request forwarding handler</li>
 * </ul>
 *
 * Build:  mvn -q package
 * Run:    java -jar target/java-reverse-proxy.jar
 */
public class App {

    public static void main(String[] args) throws Exception {
        Config cfg = Config.fromEnvironment();
        System.out.println("Java Reverse Proxy starting");
        System.out.println("  " + cfg);

        InetSocketAddress address = new InetSocketAddress(cfg.listenHost, cfg.listenPort);

        HttpServer server;
        if (cfg.listenHttps) {
            HttpsServer https = HttpsServer.create(address, 0);
            https.setHttpsConfigurator(new HttpsConfigurator(Tls.serverContext(cfg)));
            server = https;
        } else {
            server = HttpServer.create(address, 0);
        }

        HttpClient client = buildClient(cfg);
        ParameterPolicy policy = ParameterPolicy.fromEnvironment();
        System.out.println("  " + policy);

        server.createContext("/", new ProxyHandler(cfg, client, policy));
        server.setExecutor(Executors.newFixedThreadPool(cfg.workerThreads));

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Java Reverse Proxy shutting down");
            server.stop(0);
        }));

        server.start();
        System.out.printf("Listening on %s://%s:%d  ->  %s%n",
                cfg.listenHttps ? "https" : "http", cfg.listenHost, cfg.listenPort, cfg.targetBaseUrl());
    }

    /** Build the upstream HttpClient, honoring trust-all / custom truststore. */
    static HttpClient buildClient(Config cfg) throws Exception {
        HttpClient.Builder b = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(cfg.connectTimeoutMs));
        SSLContext upstream = Tls.upstreamContext(cfg);
        if (upstream != null) {
            b.sslContext(upstream);
        }
        return b.build();
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Config — environment-driven configuration
    // ═══════════════════════════════════════════════════════════════════════

    /** Immutable runtime configuration loaded from environment variables. */
    static final class Config {
        final boolean listenHttps;
        final String  listenHost;
        final int     listenPort;
        final int     workerThreads;

        final String  targetScheme;
        final String  targetHost;
        final int     targetPort;
        final String  targetBasePath;

        final long    connectTimeoutMs;
        final long    requestTimeoutMs;

        final boolean targetTrustAll;
        final String  targetTruststorePath;
        final String  targetTruststorePassword;

        final String  basicAuthUser;
        final String  basicAuthPassword;
        final String  basicAuthHeaderValue;

        final String  keystorePath;
        final String  keystorePassword;
        final String  keystoreType;
        final String  certCommonName;

        final boolean trustClientForwardedHeaders;

        final boolean corsEnabled;
        final String  corsAllowOrigin;
        final String  corsAllowMethods;
        final String  corsAllowHeaders;
        final String  corsExposeHeaders;
        final boolean corsAllowCredentials;
        final long    corsMaxAge;

        final Set<String> disabledMethods;

        private Config(Builder b) {
            this.listenHttps = b.listenHttps;
            this.listenHost = b.listenHost;
            this.listenPort = b.listenPort;
            this.workerThreads = b.workerThreads;
            this.targetScheme = b.targetScheme;
            this.targetHost = b.targetHost;
            this.targetPort = b.targetPort;
            this.targetBasePath = b.targetBasePath;
            this.connectTimeoutMs = b.connectTimeoutMs;
            this.requestTimeoutMs = b.requestTimeoutMs;
            this.targetTrustAll = b.targetTrustAll;
            this.targetTruststorePath = b.targetTruststorePath;
            this.targetTruststorePassword = b.targetTruststorePassword;
            this.basicAuthUser = b.basicAuthUser;
            this.basicAuthPassword = b.basicAuthPassword;
            this.basicAuthHeaderValue = b.basicAuthHeaderValue;
            this.keystorePath = b.keystorePath;
            this.keystorePassword = b.keystorePassword;
            this.keystoreType = b.keystoreType;
            this.certCommonName = b.certCommonName;
            this.trustClientForwardedHeaders = b.trustClientForwardedHeaders;
            this.corsEnabled = b.corsEnabled;
            this.corsAllowOrigin = b.corsAllowOrigin;
            this.corsAllowMethods = b.corsAllowMethods;
            this.corsAllowHeaders = b.corsAllowHeaders;
            this.corsExposeHeaders = b.corsExposeHeaders;
            this.corsAllowCredentials = b.corsAllowCredentials;
            this.corsMaxAge = b.corsMaxAge;
            this.disabledMethods = b.disabledMethods;
        }

        static Config fromEnvironment() {
            return fromEnvironment(true);
        }

        static Config fromEnvironment(boolean loadCorsFromEnvironment) {
            Builder b = new Builder();

            b.listenHttps = scheme("PROXY_LISTEN_SCHEME", true);
            b.listenHost = get("PROXY_LISTEN_HOST", "0.0.0.0");
            // PORT (container/Replit convention) wins when present, otherwise PROXY_LISTEN_PORT.
            int defaultPort = b.listenHttps ? 8443 : 8080;
            b.listenPort = optionalInt("PORT", optionalInt("PROXY_LISTEN_PORT", defaultPort));
            b.workerThreads = optionalInt("PROXY_WORKER_THREADS",
                    Math.max(8, Runtime.getRuntime().availableProcessors() * 2));

            String targetUrl = readSystemPropertyFile("target.url.file");
            if (targetUrl == null) {
                targetUrl = systemProperty("target.url");
            }
            if (targetUrl == null) {
                targetUrl = optional("TARGET_URL");
            }
            if (targetUrl != null) {
                URI uri = URI.create(targetUrl);
                if (uri.getScheme() == null || uri.getHost() == null) {
                    throw new IllegalStateException(
                            "TARGET_URL must be absolute, e.g. https://fusion.example.com:8983");
                }
                b.targetScheme = uri.getScheme().toLowerCase(Locale.ROOT);
                b.targetHost = uri.getHost();
                b.targetPort = uri.getPort() != -1 ? uri.getPort()
                        : ("https".equals(b.targetScheme) ? 443 : 80);
                b.targetBasePath = normalizeBasePath(uri.getRawPath());
            } else {
                b.targetScheme = scheme("TARGET_SCHEME", false) ? "https" : "http";
                b.targetHost = required("TARGET_HOST");
                b.targetPort = optionalInt("TARGET_PORT", "https".equals(b.targetScheme) ? 443 : 80);
                b.targetBasePath = normalizeBasePath(get("TARGET_BASE_PATH", ""));
            }

            b.connectTimeoutMs = optionalLong("TARGET_CONNECT_TIMEOUT_MS", 10_000L);
            b.requestTimeoutMs = optionalLong("TARGET_REQUEST_TIMEOUT_MS", 60_000L);

            b.targetTrustAll = bool("TARGET_TRUST_ALL", false);
            b.targetTruststorePath = optional("TARGET_TRUSTSTORE_PATH");
            b.targetTruststorePassword = optional("TARGET_TRUSTSTORE_PASSWORD");

            String basicAuthKey = readSystemPropertyFile("target.authkey.file");
            b.basicAuthUser = optional("TARGET_BASIC_AUTH_USER");
            b.basicAuthPassword = optional("TARGET_BASIC_AUTH_PASSWORD");
            if (basicAuthKey != null && (b.basicAuthUser != null || b.basicAuthPassword != null)) {
                throw new IllegalStateException(
                        "Use either target.authkey.file or TARGET_BASIC_AUTH_USER/TARGET_BASIC_AUTH_PASSWORD, not both");
            }
            b.basicAuthHeaderValue = basicAuthKey == null ? null : basicAuthHeader(basicAuthKey);
            if (b.basicAuthUser != null && b.basicAuthPassword == null) {
                throw new IllegalStateException(
                        "TARGET_BASIC_AUTH_USER is set but TARGET_BASIC_AUTH_PASSWORD is missing");
            }

            b.keystorePath = get("TLS_KEYSTORE_PATH", "certs/proxy-keystore.p12");
            b.keystorePassword = get("TLS_KEYSTORE_PASSWORD", "changeit");
            b.keystoreType = get("TLS_KEYSTORE_TYPE", "PKCS12");
            b.certCommonName = get("TLS_CERT_CN", "localhost");

            // Secure default: at the edge, do not trust client-supplied X-Forwarded-* headers.
            // Set true only when this proxy sits behind a trusted load balancer / proxy.
            b.trustClientForwardedHeaders = bool("FORWARDED_TRUST_CLIENT_HEADERS", false);

            if (loadCorsFromEnvironment) {
                b.corsEnabled = bool("CORS_ENABLED", true);
                b.corsAllowOrigin = get("CORS_ALLOW_ORIGIN", "*");
                b.corsAllowMethods = get("CORS_ALLOW_METHODS", "GET,POST,PUT,PATCH,DELETE,OPTIONS,HEAD");
                b.corsAllowHeaders = get("CORS_ALLOW_HEADERS", "*");
                b.corsExposeHeaders = optional("CORS_EXPOSE_HEADERS");
                b.corsAllowCredentials = bool("CORS_ALLOW_CREDENTIALS", false);
                b.corsMaxAge = optionalLong("CORS_MAX_AGE", 3600L);
                if (b.corsAllowCredentials && "*".equals(b.corsAllowOrigin.trim())) {
                    System.out.println("WARNING: CORS_ALLOW_CREDENTIALS=true with CORS_ALLOW_ORIGIN=* — "
                            + "the wildcard origin will be reflected per-request (credentials forbid a literal '*').");
                }
            } else {
                // BFF mode obtains its CORS policy exclusively from allowed.json.
                b.corsEnabled = true;
                b.corsAllowOrigin = "*";
                b.corsAllowMethods = "GET,POST,DELETE,OPTIONS";
                b.corsAllowHeaders = "*";
                b.corsExposeHeaders = null;
                b.corsAllowCredentials = false;
                b.corsMaxAge = 3600L;
            }

            // Denylist of HTTP verbs to turn off; disabled methods get HTTP 405 and are
            // dropped from the advertised CORS Allow-Methods. Empty = every verb allowed.
            b.disabledMethods = parseMethodList(optional("PROXY_DISABLED_METHODS"));

            return new Config(b);
        }

        /**
         * Parse a comma-separated verb list into an ordered, de-duplicated set of upper-cased,
         * whitespace-trimmed method names. {@code null} or blank entries yield an empty set.
         */
        static Set<String> parseMethodList(String raw) {
            Set<String> methods = new LinkedHashSet<>();
            if (raw != null) {
                for (String m : raw.split(",")) {
                    String t = m.trim().toUpperCase(Locale.ROOT);
                    if (!t.isEmpty()) {
                        methods.add(t);
                    }
                }
            }
            return methods;
        }

        String targetBaseUrl() {
            return targetScheme + "://" + targetHost + ":" + targetPort + targetBasePath;
        }

        boolean hasBasicAuth() {
            return basicAuthHeaderValue != null
                    || (basicAuthUser != null && !basicAuthUser.isBlank());
        }

        @Override
        public String toString() {
            return "Config{listen=" + (listenHttps ? "https" : "http") + "://" + listenHost + ":" + listenPort
                    + ", target=" + targetBaseUrl()
                    + ", workerThreads=" + workerThreads
                    + ", trustAllUpstream=" + targetTrustAll
                    + ", upstreamBasicAuth=" + hasBasicAuth()
                    + ", connectTimeoutMs=" + connectTimeoutMs
                    + ", requestTimeoutMs=" + requestTimeoutMs
                    + ", trustClientForwardedHeaders=" + trustClientForwardedHeaders
                    + ", cors=" + (corsEnabled ? "enabled(origin=" + corsAllowOrigin
                            + ", credentials=" + corsAllowCredentials + ")" : "disabled")
                    + ", disabledMethods=" + (disabledMethods.isEmpty() ? "none" : disabledMethods) + "}";
        }

        private static final class Builder {
            boolean listenHttps;
            String listenHost;
            int listenPort;
            int workerThreads;
            String targetScheme;
            String targetHost;
            int targetPort;
            String targetBasePath;
            long connectTimeoutMs;
            long requestTimeoutMs;
            boolean targetTrustAll;
            String targetTruststorePath;
            String targetTruststorePassword;
            String basicAuthUser;
            String basicAuthPassword;
            String basicAuthHeaderValue;
            String keystorePath;
            String keystorePassword;
            String keystoreType;
            String certCommonName;
            boolean trustClientForwardedHeaders;
            boolean corsEnabled;
            String corsAllowOrigin;
            String corsAllowMethods;
            String corsAllowHeaders;
            String corsExposeHeaders;
            boolean corsAllowCredentials;
            long corsMaxAge;
            Set<String> disabledMethods;
        }
    }

    /** CORS behavior consumed by the proxy handler. BFF mode supplies this from allowed.json. */
    static final class CorsSettings {
        final boolean enabled;
        final String allowOrigin;
        final String allowMethods;
        final String allowHeaders;
        final String exposeHeaders;
        final boolean allowCredentials;
        final long maxAge;

        CorsSettings(
                boolean enabled,
                String allowOrigin,
                String allowMethods,
                String allowHeaders,
                String exposeHeaders,
                boolean allowCredentials,
                long maxAge) {
            this.enabled = enabled;
            this.allowOrigin = allowOrigin;
            this.allowMethods = allowMethods;
            this.allowHeaders = allowHeaders;
            this.exposeHeaders = exposeHeaders;
            this.allowCredentials = allowCredentials;
            this.maxAge = maxAge;
        }

        static CorsSettings fromConfig(Config cfg) {
            return new CorsSettings(
                    cfg.corsEnabled,
                    cfg.corsAllowOrigin,
                    cfg.corsAllowMethods,
                    cfg.corsAllowHeaders,
                    cfg.corsExposeHeaders,
                    cfg.corsAllowCredentials,
                    cfg.corsMaxAge);
        }

        @Override
        public String toString() {
            return "CorsSettings{enabled=" + enabled
                    + ", allowOrigin=" + allowOrigin
                    + ", allowMethods=" + allowMethods
                    + ", allowHeaders=" + allowHeaders
                    + ", exposeHeaders=" + exposeHeaders
                    + ", allowCredentials=" + allowCredentials
                    + ", maxAge=" + maxAge + "}";
        }
    }

    // ── Environment helpers ──────────────────────────────────────────────────

    static String optional(String key) {
        String v = System.getenv(key);
        if (v == null) {
            return null;
        }
        v = v.trim();
        return v.isEmpty() ? null : v;
    }

    private static String systemProperty(String key) {
        String value = System.getProperty(key);
        if (value == null) {
            return null;
        }
        value = value.trim();
        return value.isEmpty() ? null : value;
    }

    static String readSystemPropertyFile(String propertyName) {
        String filePath = systemProperty(propertyName);
        if (filePath == null) {
            return null;
        }
        try {
            String value = Files.readString(Path.of(filePath), StandardCharsets.UTF_8).trim();
            if (value.isEmpty()) {
                throw new IllegalStateException(
                        "The file configured by system property '" + propertyName + "' is empty");
            }
            return value;
        } catch (IOException | IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Cannot read the file configured by system property '" + propertyName + "'", e);
        }
    }

    private static String basicAuthHeader(String credential) {
        try {
            byte[] decoded = Base64.getDecoder().decode(credential);
            boolean hasUsernameSeparator = false;
            for (byte value : decoded) {
                if (value == ':') {
                    hasUsernameSeparator = true;
                    break;
                }
            }
            if (!hasUsernameSeparator) {
                throw new IllegalArgumentException("Basic credential must encode username:password");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "The file configured by system property 'target.authkey.file' must contain "
                            + "a valid Base64-encoded username:password credential",
                    e);
        }
        return "Basic " + credential;
    }

    static String get(String key, String def) {
        String v = optional(key);
        return v != null ? v : def;
    }

    static String required(String key) {
        String v = optional(key);
        if (v == null) {
            throw new IllegalStateException("Required environment variable '" + key + "' is not set");
        }
        return v;
    }

    static int optionalInt(String key, int def) {
        String v = optional(key);
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Environment variable '" + key + "' must be an integer, got: " + v);
        }
    }

    static long optionalLong(String key, long def) {
        String v = optional(key);
        if (v == null) {
            return def;
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("Environment variable '" + key + "' must be a long, got: " + v);
        }
    }

    static boolean bool(String key, boolean def) {
        String v = optional(key);
        if (v == null) {
            return def;
        }
        return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("yes");
    }

    /** True when the env value names HTTPS; defaults to {@code defHttps} when unset. */
    static boolean scheme(String key, boolean defHttps) {
        String v = optional(key);
        return v == null ? defHttps : v.equalsIgnoreCase("https");
    }

    static String normalizeBasePath(String path) {
        if (path == null || path.isBlank() || "/".equals(path)) {
            return "";
        }
        String p = path.trim();
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    // ═══════════════════════════════════════════════════════════════════════
    // ParameterPolicy — inspect & rewrite start / rows
    // ═══════════════════════════════════════════════════════════════════════

    /**
     * Inspects and rewrites the SOLR/Fusion paging parameters {@code start} and
     * {@code rows}.
     *
     * <p>Rules (all bounds are env-configurable):
     * <ul>
     *   <li>If the parameter is absent, the configured default is injected.</li>
     *   <li>If present but not a non-negative integer, the request is rejected
     *       (HTTP 400) when {@code PARAM_REJECT_INVALID=true} (default), or reset
     *       to the default otherwise.</li>
     *   <li>{@code rows} is clamped to {@code [0, PARAM_ROWS_MAX]}.</li>
     *   <li>{@code start} is clamped to {@code [0, PARAM_START_MAX]} when a max
     *       is configured.</li>
     * </ul>
     */
    static final class ParameterPolicy {
        final int startDefault;
        final int rowsDefault;
        final int rowsMax;
        final int startMax;     // -1 means unbounded
        final boolean rejectInvalid;

        ParameterPolicy(int startDefault, int rowsDefault, int rowsMax, int startMax, boolean rejectInvalid) {
            this.startDefault = startDefault;
            this.rowsDefault = rowsDefault;
            this.rowsMax = rowsMax;
            this.startMax = startMax;
            this.rejectInvalid = rejectInvalid;
        }

        static ParameterPolicy fromEnvironment() {
            return new ParameterPolicy(
                    optionalInt("PARAM_START_DEFAULT", 0),
                    optionalInt("PARAM_ROWS_DEFAULT", 10),
                    optionalInt("PARAM_ROWS_MAX", 100),
                    optionalInt("PARAM_START_MAX", -1),
                    bool("PARAM_REJECT_INVALID", true));
        }

        /** Result of applying the policy: either a rewritten query or a rejection. */
        static final class Result {
            final boolean rejected;
            final String rejectionMessage;
            final String query;            // rebuilt query string (no leading '?')
            final List<String> notes;      // human-readable description of changes

            private Result(boolean rejected, String rejectionMessage, String query, List<String> notes) {
                this.rejected = rejected;
                this.rejectionMessage = rejectionMessage;
                this.query = query;
                this.notes = notes;
            }

            static Result reject(String message) {
                return new Result(true, message, null, List.of());
            }

            static Result ok(String query, List<String> notes) {
                return new Result(false, null, query, notes);
            }
        }

        /**
         * Apply the policy to a raw (URL-encoded) query string. Parameters other
         * than {@code start}/{@code rows} are preserved verbatim, including order
         * and duplicates.
         */
        Result apply(String rawQuery) {
            List<String[]> params = parseQuery(rawQuery);
            List<String> notes = new ArrayList<>();

            String startValue = lastValue(params, "start");
            String rowsValue = lastValue(params, "rows");

            Integer start = normalize("start", startValue, startDefault, startMax, notes);
            if (start == null) {
                return Result.reject("Query parameter 'start' must be a non-negative integer");
            }
            Integer rows = normalize("rows", rowsValue, rowsDefault, rowsMax, notes);
            if (rows == null) {
                return Result.reject("Query parameter 'rows' must be a non-negative integer");
            }

            // Rebuild: drop existing start/rows, keep everything else, then append normalized values.
            StringBuilder sb = new StringBuilder();
            for (String[] kv : params) {
                String key = kv[0];
                if (key.equalsIgnoreCase("start") || key.equalsIgnoreCase("rows")) {
                    continue;
                }
                appendParam(sb, kv[0], kv[1]);
            }
            appendParam(sb, "start", Integer.toString(start));
            appendParam(sb, "rows", Integer.toString(rows));

            return Result.ok(sb.toString(), notes);
        }

        /**
         * Validate/clamp a single integer parameter.
         *
         * @return the normalized value, or {@code null} when the value is invalid
         *         and the policy is configured to reject invalid input.
         */
        private Integer normalize(String name, String raw, int def, int max, List<String> notes) {
            int value;
            if (raw == null) {
                notes.add(name + " defaulted to " + def);
                value = def;
            } else {
                try {
                    value = Integer.parseInt(raw.trim());
                } catch (NumberFormatException e) {
                    if (rejectInvalid) {
                        return null;
                    }
                    notes.add(name + " invalid ('" + raw + "') reset to " + def);
                    value = def;
                }
                if (value < 0) {
                    if (rejectInvalid) {
                        return null;
                    }
                    notes.add(name + " negative (" + value + ") reset to " + def);
                    value = def;
                }
            }
            if (max >= 0 && value > max) {
                notes.add(name + " clamped from " + value + " to max " + max);
                value = max;
            }
            return value;
        }

        @Override
        public String toString() {
            return "ParameterPolicy{startDefault=" + startDefault
                    + ", rowsDefault=" + rowsDefault
                    + ", rowsMax=" + rowsMax
                    + ", startMax=" + (startMax < 0 ? "unbounded" : startMax)
                    + ", rejectInvalid=" + rejectInvalid + "}";
        }
    }

    /** Parse a raw query string into ordered (decoded-key, decoded-value) pairs. */
    static List<String[]> parseQuery(String rawQuery) {
        List<String[]> out = new ArrayList<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return out;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String val = eq >= 0 ? pair.substring(eq + 1) : "";
            out.add(new String[]{urlDecode(key), urlDecode(val)});
        }
        return out;
    }

    static String lastValue(List<String[]> params, String key) {
        String found = null;
        for (String[] kv : params) {
            if (kv[0].equalsIgnoreCase(key)) {
                found = kv[1];
            }
        }
        return found;
    }

    static void appendParam(StringBuilder sb, String key, String value) {
        if (sb.length() > 0) {
            sb.append('&');
        }
        sb.append(urlEncode(key)).append('=').append(urlEncode(value));
    }

    static String urlDecode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    static String urlEncode(String s) {
        // application/x-www-form-urlencoded encodes space as '+'; convert to %20 for query parts.
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // ProxyHandler — forward the request upstream
    // ═══════════════════════════════════════════════════════════════════════

    /** Hop-by-hop headers that must not be forwarded (RFC 7230 §6.1) plus length/host. */
    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length");

    static final class ProxyHandler implements HttpHandler {
        // The HTTP verbs this proxy forwards upstream, independent of any CORS
        // configuration (CORS only governs browser preflight, not actual proxying).
        private static final String[] SUPPORTED_METHODS =
                {"GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"};

        private final Config cfg;
        private final HttpClient client;
        private final ParameterPolicy policy;
        private final CorsSettings cors;
        private final Set<String> requestHeaderAllowlist;

        ProxyHandler(Config cfg, HttpClient client, ParameterPolicy policy) {
            this(cfg, client, policy, CorsSettings.fromConfig(cfg));
        }

        ProxyHandler(Config cfg, HttpClient client, ParameterPolicy policy, CorsSettings cors) {
            this(cfg, client, policy, cors, null);
        }

        ProxyHandler(
                Config cfg,
                HttpClient client,
                ParameterPolicy policy,
                CorsSettings cors,
                Set<String> requestHeaderAllowlist) {
            this.cfg = cfg;
            this.client = client;
            this.policy = policy;
            this.cors = cors;
            this.requestHeaderAllowlist = requestHeaderAllowlist;
        }

        @Override
        public void handle(HttpExchange exchange) {
            long started = System.currentTimeMillis();
            String method = exchange.getRequestMethod();
            URI requestUri = exchange.getRequestURI();
            String path = requestUri.getRawPath();

            try {
                // CORS headers are applied to every response (when the origin is allowed).
                applyCorsHeaders(exchange, false);

                // Short-circuit CORS preflight requests instead of forwarding them upstream.
                if (cors.enabled && "OPTIONS".equalsIgnoreCase(method)
                        && exchange.getRequestHeaders().getFirst("Origin") != null
                        && exchange.getRequestHeaders().getFirst("Access-Control-Request-Method") != null) {
                    applyCorsHeaders(exchange, true);
                    exchange.sendResponseHeaders(204, -1);
                    System.out.printf("%s %s -> 204 (CORS preflight)%n", method, path);
                    return;
                }

                // Lightweight liveness endpoints handled locally (not proxied).
                if (("/healthz".equals(path) || "/healthcheck".equals(path))
                        && "GET".equalsIgnoreCase(method)) {
                    writeJson(exchange, 200, "{\"status\":\"ok\"}");
                    return;
                }

                // Reject HTTP verbs turned off via PROXY_DISABLED_METHODS.
                if (cfg.disabledMethods.contains(method.toUpperCase(Locale.ROOT))) {
                    exchange.getResponseHeaders().set("Allow", protocolAllowedMethods(cfg.disabledMethods));
                    System.out.printf("%s %s -> 405 (method disabled)%n", method, path);
                    writeJson(exchange, 405,
                            "{\"error\":\"Method not allowed\",\"method\":\"" + jsonEscape(method) + "\"}");
                    return;
                }

                ParameterPolicy.Result decision = policy.apply(requestUri.getRawQuery());
                if (decision.rejected) {
                    System.out.printf("%s %s -> 400 (%s)%n", method, path, decision.rejectionMessage);
                    writeJson(exchange, 400,
                            "{\"error\":\"" + jsonEscape(decision.rejectionMessage) + "\"}");
                    return;
                }
                if (!decision.notes.isEmpty()) {
                    System.out.println("  param policy: " + String.join("; ", decision.notes));
                }

                String targetUri = cfg.targetScheme + "://" + cfg.targetHost + ":" + cfg.targetPort
                        + cfg.targetBasePath + path
                        + (decision.query.isEmpty() ? "" : "?" + decision.query);

                byte[] body = exchange.getRequestBody().readAllBytes();

                HttpRequest.Builder up = HttpRequest.newBuilder()
                        .uri(URI.create(targetUri))
                        .timeout(Duration.ofMillis(cfg.requestTimeoutMs))
                        .method(method, body.length == 0
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(body));

                copyRequestHeaders(exchange, up);
                addForwardingHeaders(exchange, up);
                if (cfg.basicAuthHeaderValue != null) {
                    up.setHeader("Authorization", cfg.basicAuthHeaderValue);
                } else if (cfg.hasBasicAuth()) {
                    String token = Base64.getEncoder().encodeToString(
                            (cfg.basicAuthUser + ":" + cfg.basicAuthPassword).getBytes(StandardCharsets.UTF_8));
                    up.setHeader("Authorization", "Basic " + token);
                }

                HttpResponse<byte[]> upstream =
                        client.send(up.build(), HttpResponse.BodyHandlers.ofByteArray());

                copyResponseHeaders(upstream, exchange);
                byte[] responseBody = upstream.body();
                exchange.sendResponseHeaders(upstream.statusCode(),
                        responseBody.length == 0 ? -1 : responseBody.length);
                if (responseBody.length > 0) {
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(responseBody);
                    }
                }

                System.out.printf("%s %s -> %d (%dms)%n",
                        method, path, upstream.statusCode(), System.currentTimeMillis() - started);

            } catch (IllegalArgumentException e) {
                // Malformed percent-encoding / invalid URI in the request.
                System.out.printf("%s %s -> 400 (%s)%n", method, path, e.getMessage());
                try {
                    writeJson(exchange, 400,
                            "{\"error\":\"Malformed request query\",\"detail\":\""
                                    + jsonEscape(String.valueOf(e.getMessage())) + "\"}");
                } catch (IOException ignored) {
                    // client already gone
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                System.out.printf("%s %s -> 502 (%s)%n", method, path, e.getMessage());
                try {
                    writeJson(exchange, 502,
                            "{\"error\":\"Upstream request failed\",\"detail\":\""
                                    + jsonEscape(String.valueOf(e.getMessage())) + "\"}");
                } catch (IOException ignored) {
                    // client already gone
                }
            } finally {
                exchange.close();
            }
        }

        private void copyRequestHeaders(HttpExchange exchange, HttpRequest.Builder up) {
            exchange.getRequestHeaders().forEach((name, values) -> {
                if (name == null) {
                    return;
                }
                String normalizedName = name.toLowerCase(Locale.ROOT);
                if (HOP_BY_HOP.contains(normalizedName)
                        || (requestHeaderAllowlist != null && !requestHeaderAllowlist.contains(normalizedName))) {
                    return;
                }
                for (String v : values) {
                    try {
                        up.header(name, v);
                    } catch (IllegalArgumentException ignored) {
                        // HttpClient restricts a few headers (e.g. Host); skip them.
                    }
                }
            });
        }

        /**
         * Add the standard reverse-proxy forwarding headers so the backend can see
         * the original client IP, scheme, host and port.
         *
         * <p>Behavior depends on {@code FORWARDED_TRUST_CLIENT_HEADERS}:
         * <ul>
         *   <li><b>false (default, edge-facing):</b> client-supplied {@code X-Forwarded-*}
         *       values are ignored and overwritten from the actual connection, so a
         *       direct client cannot spoof its apparent IP/scheme/host.</li>
         *   <li><b>true (behind a trusted proxy/load balancer):</b> {@code X-Forwarded-For}
         *       is chained (this hop's client IP is appended to the inbound list) and the
         *       {@code X-Forwarded-Proto/Host/Port} headers from upstream are preserved.</li>
         * </ul>
         */
        private void addForwardingHeaders(HttpExchange exchange, HttpRequest.Builder up) {
            Headers in = exchange.getRequestHeaders();
            String clientIp = clientIp(exchange);
            boolean trust = cfg.trustClientForwardedHeaders;

            String existingXff = in.getFirst("X-Forwarded-For");
            String xff = (trust && existingXff != null && !existingXff.isBlank())
                    ? existingXff + ", " + clientIp
                    : clientIp;
            setHeaderSafe(up, "X-Forwarded-For", xff);
            setHeaderSafe(up, "X-Real-IP", clientIp);

            if (!trust || in.getFirst("X-Forwarded-Proto") == null) {
                setHeaderSafe(up, "X-Forwarded-Proto", cfg.listenHttps ? "https" : "http");
            }
            String host = in.getFirst("Host");
            if (host != null && (!trust || in.getFirst("X-Forwarded-Host") == null)) {
                setHeaderSafe(up, "X-Forwarded-Host", host);
            }
            if (!trust || in.getFirst("X-Forwarded-Port") == null) {
                setHeaderSafe(up, "X-Forwarded-Port", Integer.toString(cfg.listenPort));
            }
            setHeaderSafe(up, "Via", "1.1 java-reverse-proxy");
        }

        private static String clientIp(HttpExchange exchange) {
            InetSocketAddress remote = exchange.getRemoteAddress();
            if (remote == null || remote.getAddress() == null) {
                return "unknown";
            }
            return remote.getAddress().getHostAddress();
        }

        /**
         * Apply CORS response headers based on the request {@code Origin}. Called for every
         * response (with {@code preflight=false}) and again for {@code OPTIONS} preflight
         * requests (with {@code preflight=true}, which adds the allow-methods/headers/max-age).
         * Headers are set (not added) so they never duplicate, and nothing is emitted when the
         * request has no allowed origin.
         */
        private void applyCorsHeaders(HttpExchange exchange, boolean preflight) {
            if (!cors.enabled) {
                return;
            }
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            String allowOrigin = resolveAllowOrigin(origin);
            if (allowOrigin == null) {
                return; // origin missing or not in the allowlist → emit no CORS headers
            }
            Headers out = exchange.getResponseHeaders();
            out.set("Access-Control-Allow-Origin", allowOrigin);
            if (!"*".equals(allowOrigin)) {
                out.set("Vary", "Origin");
            }
            if (cors.allowCredentials) {
                out.set("Access-Control-Allow-Credentials", "true");
            }
            if (preflight) {
                out.set("Access-Control-Allow-Methods",
                        effectiveAllowedMethods(cors.allowMethods, cfg.disabledMethods));
                String requested = exchange.getRequestHeaders().getFirst("Access-Control-Request-Headers");
                String allowHeaders = "*".equals(cors.allowHeaders) && requested != null
                        ? requested
                        : cors.allowHeaders;
                out.set("Access-Control-Allow-Headers", allowHeaders);
                out.set("Access-Control-Max-Age", Long.toString(cors.maxAge));
                // Preflight responses vary on the request's CORS negotiation headers so shared
                // caches don't serve a response computed for a different method/header set.
                out.set("Vary", "Origin, Access-Control-Request-Method, Access-Control-Request-Headers");
            } else if (cors.exposeHeaders != null) {
                out.set("Access-Control-Expose-Headers", cors.exposeHeaders);
            }
        }

        /**
         * The verbs this proxy actually accepts — {@link #SUPPORTED_METHODS} minus any
         * {@code PROXY_DISABLED_METHODS}. Used for the {@code Allow} header on a {@code 405},
         * which must reflect real protocol support and is independent of CORS configuration.
         */
        static String protocolAllowedMethods(Set<String> disabled) {
            return joinAllowed(SUPPORTED_METHODS, disabled);
        }

        /**
         * The configured CORS methods with any {@code PROXY_DISABLED_METHODS} removed.
         * Used for the preflight {@code Access-Control-Allow-Methods} advertisement only.
         */
        static String effectiveAllowedMethods(String corsAllowMethods, Set<String> disabled) {
            return joinAllowed(corsAllowMethods.split(","), disabled);
        }

        /**
         * Join {@code candidates} into a comma-separated list, trimming each entry, dropping
         * blanks, and excluding any whose upper-cased form is in {@code disabled}. Original
         * casing of each kept candidate is preserved.
         */
        private static String joinAllowed(String[] candidates, Set<String> disabled) {
            StringBuilder sb = new StringBuilder();
            for (String candidate : candidates) {
                String t = candidate.trim();
                if (t.isEmpty() || disabled.contains(t.toUpperCase(Locale.ROOT))) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(",");
                }
                sb.append(t);
            }
            return sb.toString();
        }

        /**
         * Resolve the value for {@code Access-Control-Allow-Origin}, or {@code null} when the
         * request origin is not allowed. A literal {@code *} is returned for the wildcard config
         * unless credentials are enabled (the spec forbids {@code *} with credentials), in which
         * case the caller's origin is reflected. A comma-separated allowlist reflects the origin
         * only on an exact (case-insensitive) match.
         */
        private String resolveAllowOrigin(String requestOrigin) {
            String configured = cors.allowOrigin.trim();
            if ("*".equals(configured)) {
                if (cors.allowCredentials) {
                    return requestOrigin; // reflect (may be null when no Origin header present)
                }
                return "*";
            }
            if (requestOrigin == null) {
                return null;
            }
            for (String allowed : configured.split(",")) {
                if (allowed.trim().equalsIgnoreCase(requestOrigin)) {
                    return requestOrigin;
                }
            }
            return null;
        }

        /** {@code setHeader} replaces any value copied from the client; restricted headers are skipped. */
        private static void setHeaderSafe(HttpRequest.Builder up, String name, String value) {
            try {
                up.setHeader(name, value);
            } catch (IllegalArgumentException ignored) {
                // HttpClient restricts a few header names; skip rather than fail the request.
            }
        }

        private void copyResponseHeaders(HttpResponse<byte[]> upstream, HttpExchange exchange) {
            upstream.headers().map().forEach((name, values) -> {
                if (name == null || name.startsWith(":")
                        || HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT))) {
                    return;
                }
                // When CORS is enabled this proxy owns the CORS response headers; drop any
                // the backend set so they don't conflict/duplicate with ours.
                if (cors.enabled && name.toLowerCase(Locale.ROOT).startsWith("access-control-")) {
                    return;
                }
                for (String v : values) {
                    exchange.getResponseHeaders().add(name, v);
                }
            });
        }
    }

    static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    // ═══════════════════════════════════════════════════════════════════════
    // Tls — server SSLContext (self-signed when needed) + upstream SSLContext
    // ═══════════════════════════════════════════════════════════════════════

    static final class Tls {

        /**
         * Build the listener SSLContext. When the configured keystore is missing,
         * a self-signed certificate is generated via {@code keytool} for local
         * development.
         */
        static SSLContext serverContext(Config cfg) throws Exception {
            Path keystore = Paths.get(cfg.keystorePath);
            if (!Files.exists(keystore)) {
                generateSelfSigned(cfg, keystore);
            }

            KeyStore ks = KeyStore.getInstance(cfg.keystoreType);
            try (InputStream in = Files.newInputStream(keystore)) {
                ks.load(in, cfg.keystorePassword.toCharArray());
            }

            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, cfg.keystorePassword.toCharArray());

            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, new SecureRandom());
            return ctx;
        }

        /**
         * SSLContext used for the upstream HttpClient. Returns {@code null} to use
         * the JVM default when no custom trust configuration is requested.
         */
        static SSLContext upstreamContext(Config cfg) throws Exception {
            if (cfg.targetTrustAll) {
                System.out.println("  WARNING: TARGET_TRUST_ALL=true — upstream TLS certificates are NOT verified");
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{TRUST_ALL}, new SecureRandom());
                return ctx;
            }
            if (cfg.targetTruststorePath != null) {
                KeyStore ts = KeyStore.getInstance(KeyStore.getDefaultType());
                try (InputStream in = Files.newInputStream(Paths.get(cfg.targetTruststorePath))) {
                    char[] pw = cfg.targetTruststorePassword != null
                            ? cfg.targetTruststorePassword.toCharArray() : null;
                    ts.load(in, pw);
                }
                javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory
                        .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ts);
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, tmf.getTrustManagers(), new SecureRandom());
                return ctx;
            }
            return null;
        }

        /** Generate a self-signed PKCS12 keystore using the JDK's {@code keytool}. */
        private static void generateSelfSigned(Config cfg, Path keystore) throws IOException, InterruptedException {
            System.out.println("  No keystore at " + keystore + " — generating self-signed certificate (development)");
            Path parent = keystore.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            String javaHome = System.getProperty("java.home");
            String keytool = Paths.get(javaHome, "bin", "keytool").toString();

            List<String> cmd = List.of(
                    keytool,
                    "-genkeypair",
                    "-alias", "proxy",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "3650",
                    "-storetype", cfg.keystoreType,
                    "-keystore", keystore.toString(),
                    "-storepass", cfg.keystorePassword,
                    "-keypass", cfg.keystorePassword,
                    "-dname", "CN=" + cfg.certCommonName + ", OU=Dev, O=JavaReverseProxy, L=, ST=, C=US",
                    "-ext", "SAN=DNS:" + cfg.certCommonName + ",DNS:localhost,IP:127.0.0.1");

            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = p.waitFor();
            if (code != 0) {
                throw new IOException("keytool failed to generate keystore (exit " + code + "):\n" + output);
            }
            System.out.println("  Self-signed keystore created at " + keystore);
        }

        private static final X509TrustManager TRUST_ALL = new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }
}
