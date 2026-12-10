package com.harcor.proxy;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;

/**
 * BFF-style entry point for the Java reverse proxy.
 *
 * <p>Unlike {@link App}, this entry point loads its HTTP method allowlist,
 * URL path prefixes, and client request-header allowlist from configuration,
 * validates every query parameter against an allowlist, and enforces query-size,
 * parameter-count, value-size, and paging limits before delegating accepted
 * requests to the shared proxy handler. Its CORS policy is also loaded from the
 * same {@code allowed.json} configuration. Upstream response bodies are passed
 * back to clients as bytes; the BFF does not parse or rewrite response content.
 */
public final class AppBff {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();
    private static final Set<String> PARAMETER_FIELDS = Set.of(
            "type", "maxLength", "min", "max", "default", "overflow", "repeatable", "allowedValues");
    private static final Set<String> CORS_FIELDS = Set.of(
            "enabled", "allowOrigins", "allowMethods", "allowHeaders", "exposeHeaders",
            "allowCredentials", "maxAgeSeconds");
    private static final Set<String> HOP_BY_HOP_REQUEST_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length");

    private AppBff() {
    }

    public static void main(String[] args) throws Exception {
        App.Config cfg = App.Config.fromEnvironment(false);
        Path allowConfigPath = Path.of(App.get("BFF_ALLOWED_FILE", "allowed.json"));
        BffParameterPolicy bffPolicy = BffParameterPolicy.load(allowConfigPath);
        App.ParameterPolicy pagingPolicy = bffPolicy.pagingPolicy();

        System.out.println("Java Reverse Proxy (BFF mode) starting");
        System.out.println("  " + bffPolicy);
        System.out.println("  " + bffPolicy.cors);
        System.out.println("  " + pagingPolicy);

        InetSocketAddress address = new InetSocketAddress(cfg.listenHost, cfg.listenPort);
        HttpServer server;
        if (cfg.listenHttps) {
            HttpsServer https = HttpsServer.create(address, 0);
            https.setHttpsConfigurator(new HttpsConfigurator(App.Tls.serverContext(cfg)));
            server = https;
        } else {
            server = HttpServer.create(address, 0);
        }

        App.ProxyHandler proxyHandler = new App.ProxyHandler(
                cfg, App.buildClient(cfg), pagingPolicy, bffPolicy.cors,
                bffPolicy.forwardedRequestHeaders);
        server.createContext("/", new BffHandler(bffPolicy, proxyHandler, cfg.disabledMethods));
        server.setExecutor(Executors.newFixedThreadPool(cfg.workerThreads));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("Java Reverse Proxy (BFF mode) shutting down");
            server.stop(0);
        }));

        server.start();
        System.out.printf("Listening in BFF mode on %s://%s:%d -> %s%n",
                cfg.listenHttps ? "https" : "http", cfg.listenHost, cfg.listenPort, cfg.targetBaseUrl());
    }

    /** Request methods, query limits, parameter rules, and CORS loaded from allowed.json. */
    static final class BffParameterPolicy {
        final Map<String, ParameterRule> parameters;
        final List<String> allowedMethods;
        final List<String> allowedPathPrefixes;
        final Set<String> forwardedRequestHeaders;
        final int maxQueryBytes;
        final int maxParams;
        final int maxValueLength;
        final App.CorsSettings cors;

        private BffParameterPolicy(
                Map<String, ParameterRule> parameters,
                List<String> allowedMethods,
                List<String> allowedPathPrefixes,
                Set<String> forwardedRequestHeaders,
                int maxQueryBytes,
                int maxParams,
                int maxValueLength,
                App.CorsSettings cors) {
            if (parameters.isEmpty()) {
                throw new IllegalArgumentException("The BFF parameter allowlist must not be empty");
            }
            if (maxQueryBytes < 1 || maxParams < 1 || maxValueLength < 1) {
                throw new IllegalArgumentException("BFF query limits must be positive");
            }
            this.parameters = Collections.unmodifiableMap(new HashMap<>(parameters));
            this.allowedMethods = List.copyOf(allowedMethods);
            this.allowedPathPrefixes = List.copyOf(allowedPathPrefixes);
            this.forwardedRequestHeaders = Set.copyOf(forwardedRequestHeaders);
            this.maxQueryBytes = maxQueryBytes;
            this.maxParams = maxParams;
            this.maxValueLength = maxValueLength;
            this.cors = cors;
        }

        static BffParameterPolicy load(Path path) {
            try {
                JsonNode root = JSON.readTree(path.toFile());
                if (root == null || !root.isObject()) {
                    throw new IllegalArgumentException("root must be a JSON object");
                }

                JsonNode requestLimits = requiredObject(root, "requestLimits");
                int maxQueryBytes = positiveInt(requestLimits, "maxQueryBytes");
                int maxParams = positiveInt(requestLimits, "maxParams");
                int maxValueLength = positiveInt(requestLimits, "maxValueLength");
                App.CorsSettings cors = parseCors(requiredObject(root, "cors"));
                List<String> allowedMethods = normalizeCorsTokens(
                        stringArray(root, "allowedMethods", false), true, false, "allowedMethods");
                List<String> allowedPathPrefixes = parseAllowedPathPrefixes(root);
                Set<String> forwardedRequestHeaders = parseForwardedRequestHeaders(root);
                if (!allowedMethods.contains("GET") || (cors.enabled && !allowedMethods.contains("OPTIONS"))) {
                    throw new IllegalArgumentException("'allowedMethods' must include GET"
                            + (cors.enabled ? " and OPTIONS for health checks and CORS preflight" : " for health checks"));
                }
                for (String corsMethod : cors.allowMethods.split(",")) {
                    if (!allowedMethods.contains(corsMethod)) {
                        throw new IllegalArgumentException(
                                "CORS method is not present in 'allowedMethods': " + corsMethod);
                    }
                }

                JsonNode parameterNodes = requiredObject(root, "parameters");
                Map<String, ParameterRule> parameters = new HashMap<>();
                Iterator<Map.Entry<String, JsonNode>> fields = parameterNodes.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String name = field.getKey().toLowerCase(Locale.ROOT);
                    if (!name.matches("[a-z][a-z0-9._-]{0,63}")) {
                        throw new IllegalArgumentException("invalid parameter name: " + field.getKey());
                    }
                    if (!field.getKey().equals(name) || parameters.containsKey(name)) {
                        throw new IllegalArgumentException(
                                "parameter names must be unique and lowercase: " + field.getKey());
                    }
                    parameters.put(name, ParameterRule.parse(name, field.getValue()));
                }
                requirePagingRule(parameters, "start");
                requirePagingRule(parameters, "rows");
                return new BffParameterPolicy(
                        parameters, allowedMethods, allowedPathPrefixes, forwardedRequestHeaders,
                        maxQueryBytes, maxParams, maxValueLength, cors);
            } catch (IOException | IllegalArgumentException e) {
                throw new IllegalStateException(
                        "Cannot load BFF parameter configuration from " + path + ": " + e.getMessage(), e);
            }
        }

        private static JsonNode requiredObject(JsonNode parent, String name) {
            JsonNode value = parent.get(name);
            if (value == null || !value.isObject()) {
                throw new IllegalArgumentException("'" + name + "' must be a JSON object");
            }
            return value;
        }

        private static List<String> parseAllowedPathPrefixes(JsonNode root) {
            List<String> configured = stringArray(root, "allowedPathPrefixes", true);
            List<String> normalized = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String prefix : configured) {
                URI path;
                try {
                    path = URI.create(prefix);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("invalid URL path prefix: " + prefix, e);
                }
                if (!prefix.startsWith("/")
                        || path.isAbsolute()
                        || path.getRawAuthority() != null
                        || path.getRawQuery() != null
                        || path.getRawFragment() != null
                        || !prefix.equals(path.getRawPath())
                        || prefix.contains("//")
                        || prefix.indexOf('\\') >= 0
                        || hasDotSegments(path.getPath())) {
                    throw new IllegalArgumentException(
                            "'allowedPathPrefixes' entries must be absolute URL paths without query, fragment, "
                                    + "duplicate slashes, backslashes, or dot segments: " + prefix);
                }
                String canonical = prefix;
                while (canonical.length() > 1 && canonical.endsWith("/")) {
                    canonical = canonical.substring(0, canonical.length() - 1);
                }
                if (!seen.add(canonical)) {
                    throw new IllegalArgumentException(
                            "'allowedPathPrefixes' must not contain duplicates: " + prefix);
                }
                normalized.add(canonical);
            }
            return List.copyOf(normalized);
        }

        private static Set<String> parseForwardedRequestHeaders(JsonNode root) {
            List<String> configured = stringArray(root, "forwardedRequestHeaders", true);
            Set<String> normalized = new HashSet<>();
            for (String header : configured) {
                String name = header.toLowerCase(Locale.ROOT);
                if (!header.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                    throw new IllegalArgumentException(
                            "invalid header name in 'forwardedRequestHeaders': " + header);
                }
                if (HOP_BY_HOP_REQUEST_HEADERS.contains(name)) {
                    throw new IllegalArgumentException(
                            "hop-by-hop and transport headers cannot be allowlisted: " + header);
                }
                if (!normalized.add(name)) {
                    throw new IllegalArgumentException(
                            "'forwardedRequestHeaders' must not contain duplicate names: " + header);
                }
            }
            return Set.copyOf(normalized);
        }

        private static boolean hasDotSegments(String path) {
            for (String segment : path.split("/", -1)) {
                if (".".equals(segment) || "..".equals(segment)) {
                    return true;
                }
            }
            return false;
        }

        private static int positiveInt(JsonNode parent, String name) {
            JsonNode value = parent.get(name);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1) {
                throw new IllegalArgumentException("'" + name + "' must be a positive 32-bit integer");
            }
            return value.intValue();
        }

        private static App.CorsSettings parseCors(JsonNode node) {
            Iterator<String> fieldNames = node.fieldNames();
            while (fieldNames.hasNext()) {
                String field = fieldNames.next();
                if (!CORS_FIELDS.contains(field)) {
                    throw new IllegalArgumentException("unknown CORS setting: " + field);
                }
            }

            boolean enabled = requiredBoolean(node, "enabled");
            boolean allowCredentials = requiredBoolean(node, "allowCredentials");
            List<String> origins = stringArray(node, "allowOrigins", false);
            if (origins.isEmpty()) {
                throw new IllegalArgumentException("'allowOrigins' must not be empty");
            }
            Set<String> normalizedOrigins = new HashSet<>();
            for (String origin : origins) {
                String normalized = origin.toLowerCase(Locale.ROOT);
                if (!normalizedOrigins.add(normalized)) {
                    throw new IllegalArgumentException("'allowOrigins' must not contain duplicates");
                }
                if (!"*".equals(origin)) {
                    URI parsed;
                    try {
                        parsed = URI.create(origin);
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("invalid CORS origin: " + origin, e);
                    }
                    String scheme = parsed.getScheme();
                    if (scheme == null || (!"http".equalsIgnoreCase(scheme)
                            && !"https".equalsIgnoreCase(scheme))
                            || parsed.getHost() == null
                            || parsed.getRawUserInfo() != null
                            || (parsed.getRawPath() != null && !parsed.getRawPath().isEmpty())
                            || parsed.getRawQuery() != null
                            || parsed.getRawFragment() != null) {
                        throw new IllegalArgumentException("invalid CORS origin: " + origin);
                    }
                }
            }
            if (origins.contains("*") && origins.size() > 1) {
                throw new IllegalArgumentException("'*' must be the only entry in 'allowOrigins'");
            }
            if (allowCredentials && origins.contains("*")) {
                throw new IllegalArgumentException(
                        "credentialed CORS requires explicit origins, not '*'");
            }

            List<String> methods = stringArray(node, "allowMethods", false);
            if (methods.isEmpty()) {
                throw new IllegalArgumentException("'allowMethods' must not be empty");
            }
            methods = normalizeCorsTokens(methods, true, false, "allowMethods");

            List<String> headers = normalizeCorsTokens(
                    stringArray(node, "allowHeaders", true), false, true, "allowHeaders");
            List<String> exposeHeaders = normalizeCorsTokens(
                    stringArray(node, "exposeHeaders", true), false, true, "exposeHeaders");
            long maxAge = nonNegativeLong(node, "maxAgeSeconds");

            return new App.CorsSettings(
                    enabled,
                    String.join(",", origins),
                    String.join(",", methods),
                    String.join(",", headers),
                    exposeHeaders.isEmpty() ? null : String.join(", ", exposeHeaders),
                    allowCredentials,
                    maxAge);
        }

        private static List<String> stringArray(JsonNode parent, String field, boolean allowEmpty) {
            JsonNode values = parent.get(field);
            if (values == null || !values.isArray()) {
                throw new IllegalArgumentException("'" + field + "' must be an array of strings");
            }
            if (!allowEmpty && values.isEmpty()) {
                throw new IllegalArgumentException("'" + field + "' must not be empty");
            }
            List<String> result = new ArrayList<>();
            for (JsonNode value : values) {
                if (!value.isTextual() || value.textValue().isBlank()) {
                    throw new IllegalArgumentException("'" + field + "' entries must be non-empty strings");
                }
                String text = value.textValue().trim();
                if (text.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("'" + field + "' entries must not contain control characters");
                }
                result.add(text);
            }
            return result;
        }

        private static List<String> normalizeCorsTokens(
                List<String> values, boolean uppercase, boolean allowWildcard, String field) {
            List<String> normalized = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String value : values) {
                String token = uppercase ? value.toUpperCase(Locale.ROOT) : value;
                if (!"*".equals(token) && !token.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                    throw new IllegalArgumentException("invalid token in '" + field + "': " + value);
                }
                if ("*".equals(token) && !allowWildcard) {
                    throw new IllegalArgumentException("'*' is not allowed in '" + field + "'");
                }
                if (!seen.add(token.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("'" + field + "' must not contain duplicates");
                }
                normalized.add(token);
            }
            if (normalized.contains("*") && normalized.size() > 1) {
                throw new IllegalArgumentException("'*' must be the only entry in '" + field + "'");
            }
            return normalized;
        }

        private static long nonNegativeLong(JsonNode parent, String field) {
            JsonNode value = parent.get(field);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
                throw new IllegalArgumentException("'" + field + "' must be a non-negative 64-bit integer");
            }
            return value.longValue();
        }

        private static boolean requiredBoolean(JsonNode parent, String field) {
            JsonNode value = parent.get(field);
            if (value == null || !value.isBoolean()) {
                throw new IllegalArgumentException("'" + field + "' must be a boolean");
            }
            return value.booleanValue();
        }

        private static void requirePagingRule(Map<String, ParameterRule> parameters, String name) {
            ParameterRule rule = parameters.get(name);
            if (rule == null || !"integer".equals(rule.type) || rule.minimum != 0
                    || rule.maximum == null || rule.defaultValue == null
                    || rule.defaultValue < rule.minimum || rule.defaultValue > rule.maximum
                    || !"clamp".equals(rule.overflow)) {
                throw new IllegalArgumentException(
                        "'" + name + "' must be an integer with min 0, finite max, valid default, and overflow=clamp");
            }
        }

        App.ParameterPolicy pagingPolicy() {
            ParameterRule start = parameters.get("start");
            ParameterRule rows = parameters.get("rows");
            return new App.ParameterPolicy(
                    start.defaultValue,
                    rows.defaultValue,
                    rows.maximum,
                    start.maximum,
                    true);
        }

        /** Match path prefixes only at URL path-segment boundaries. */
        boolean allowsPath(String rawPath) {
            if (allowedPathPrefixes.isEmpty()) {
                return true;
            }
            if (rawPath == null) {
                return false;
            }
            final String decodedPath;
            try {
                decodedPath = URI.create(rawPath).getPath();
            } catch (IllegalArgumentException e) {
                return false;
            }
            if (decodedPath == null || hasDotSegments(decodedPath)) {
                return false;
            }
            for (String prefix : allowedPathPrefixes) {
                if ("/".equals(prefix)) {
                    return decodedPath.startsWith("/");
                }
                if (rawPath.equals(prefix) || rawPath.startsWith(prefix + "/")) {
                    return true;
                }
            }
            return false;
        }

        /** Returns {@code null} when valid, otherwise a safe client-facing rejection reason. */
        String validate(String rawQuery) {
            if (rawQuery == null || rawQuery.isEmpty()) {
                return null;
            }
            if (rawQuery.getBytes(StandardCharsets.UTF_8).length > maxQueryBytes) {
                return "Query string exceeds the configured size limit";
            }

            final List<String[]> params;
            try {
                params = App.parseQuery(rawQuery);
            } catch (IllegalArgumentException e) {
                return "Query string contains invalid encoding";
            }
            if (params.size() > maxParams) {
                return "Query string contains too many parameters";
            }

            Set<String> seen = new HashSet<>();
            for (String[] pair : params) {
                String name = pair[0].toLowerCase(Locale.ROOT);
                String value = pair[1];
                if (!name.matches("[a-zA-Z][a-zA-Z0-9._-]{0,63}")) {
                    return "Query parameter name is invalid";
                }
                ParameterRule rule = parameters.get(name);
                if (rule == null) {
                    return "Query parameter is not allowed: " + name;
                }
                if (value.length() > Math.min(maxValueLength, rule.maxLength)) {
                    return "Query parameter value exceeds the configured size limit";
                }
                if (value.chars().anyMatch(Character::isISOControl)) {
                    return "Query parameter value contains a control character";
                }
                if (!rule.repeatable && !seen.add(name)) {
                    return "Query parameter must not be repeated: " + name;
                }
                if ("integer".equals(rule.type)) {
                    Integer parsed = parseNonNegativeInt(value);
                    if (parsed == null || parsed < rule.minimum) {
                        return "Query parameter '" + name + "' must be an integer of at least " + rule.minimum;
                    }
                    if (rule.maximum != null && parsed > rule.maximum && !"clamp".equals(rule.overflow)) {
                        return "Query parameter '" + name + "' exceeds the maximum of " + rule.maximum;
                    }
                }
                if ("enum".equals(rule.type) || "boolean".equals(rule.type)) {
                    if (!rule.allowedValues.contains(value.toLowerCase(Locale.ROOT))) {
                        return "Query parameter '" + name + "' has an unsupported value";
                    }
                }
            }
            return null;
        }

        private static Integer parseNonNegativeInt(String value) {
            if (!value.matches("[0-9]+")) {
                return null;
            }
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        @Override
        public String toString() {
            return "BffParameterPolicy{allowedParams=" + parameters.keySet()
                    + ", allowedPathPrefixes=" + allowedPathPrefixes
                    + ", forwardedRequestHeaders=" + forwardedRequestHeaders
                    + ", maxQueryBytes=" + maxQueryBytes
                    + ", maxParams=" + maxParams
                    + ", maxValueLength=" + maxValueLength + "}";
        }
    }

    /** Validation rule for a single allowlisted Solr query parameter. */
    static final class ParameterRule {
        final String type;
        final int maxLength;
        final int minimum;
        final Integer maximum;
        final Integer defaultValue;
        final String overflow;
        final boolean repeatable;
        final Set<String> allowedValues;

        private ParameterRule(
                String type,
                int maxLength,
                int minimum,
                Integer maximum,
                Integer defaultValue,
                String overflow,
                boolean repeatable,
                Set<String> allowedValues) {
            this.type = type;
            this.maxLength = maxLength;
            this.minimum = minimum;
            this.maximum = maximum;
            this.defaultValue = defaultValue;
            this.overflow = overflow;
            this.repeatable = repeatable;
            this.allowedValues = allowedValues;
        }

        static ParameterRule parse(String name, JsonNode node) {
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("rule for '" + name + "' must be a JSON object");
            }
            node.fieldNames().forEachRemaining(field -> {
                if (!PARAMETER_FIELDS.contains(field)) {
                    throw new IllegalArgumentException("unknown rule field '" + field + "' for '" + name + "'");
                }
            });

            String type = text(node, "type", true).toLowerCase(Locale.ROOT);
            if (!Set.of("string", "query", "integer", "boolean", "enum").contains(type)) {
                throw new IllegalArgumentException("unsupported type '" + type + "' for '" + name + "'");
            }
            int maxLength = BffParameterPolicy.positiveInt(node, "maxLength");
            boolean repeatable = optionalBoolean(node, "repeatable", false);
            String overflow = optionalText(node, "overflow", "reject").toLowerCase(Locale.ROOT);
            if (!Set.of("reject", "clamp").contains(overflow)
                    || ("clamp".equals(overflow)
                            && (!"integer".equals(type) || !Set.of("start", "rows").contains(name)))) {
                throw new IllegalArgumentException("invalid overflow rule for '" + name + "'");
            }

            int minimum = 0;
            Integer maximum = null;
            Integer defaultValue = null;
            if ("integer".equals(type)) {
                minimum = requiredInt(node, "min");
                maximum = requiredInt(node, "max");
                if (minimum < 0 || maximum < minimum) {
                    throw new IllegalArgumentException("invalid integer range for '" + name + "'");
                }
                if (node.has("default")) {
                    defaultValue = requiredInt(node, "default");
                    if (defaultValue < minimum || defaultValue > maximum) {
                        throw new IllegalArgumentException("default is outside the range for '" + name + "'");
                    }
                }
            } else if (node.has("min") || node.has("max") || node.has("default") || node.has("overflow")) {
                throw new IllegalArgumentException("integer constraints used on non-integer parameter '" + name + "'");
            }

            Set<String> allowedValues = parseAllowedValues(node, name, type);
            return new ParameterRule(
                    type, maxLength, minimum, maximum, defaultValue, overflow, repeatable, allowedValues);
        }

        private static Set<String> parseAllowedValues(JsonNode node, String name, String type) {
            if (!"enum".equals(type) && !"boolean".equals(type)) {
                if (node.has("allowedValues")) {
                    throw new IllegalArgumentException("'allowedValues' only applies to enum/boolean: " + name);
                }
                return Set.of();
            }
            JsonNode values = node.get("allowedValues");
            if (values == null || !values.isArray() || values.isEmpty()) {
                throw new IllegalArgumentException("'" + name + "' requires a non-empty allowedValues array");
            }
            Set<String> normalized = new HashSet<>();
            for (JsonNode value : values) {
                if (!value.isTextual() || value.textValue().isBlank()) {
                    throw new IllegalArgumentException("allowedValues for '" + name + "' must be strings");
                }
                normalized.add(value.textValue().toLowerCase(Locale.ROOT));
            }
            return Set.copyOf(normalized);
        }

        private static String text(JsonNode node, String field, boolean required) {
            JsonNode value = node.get(field);
            if (value == null && !required) {
                return null;
            }
            if (value == null || !value.isTextual() || value.textValue().isBlank()) {
                throw new IllegalArgumentException("'" + field + "' must be a non-empty string");
            }
            return value.textValue();
        }

        private static String optionalText(JsonNode node, String field, String fallback) {
            String value = text(node, field, false);
            return value == null ? fallback : value;
        }

        private static int requiredInt(JsonNode node, String field) {
            JsonNode value = node.get(field);
            if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
                throw new IllegalArgumentException("'" + field + "' must be a 32-bit integer");
            }
            return value.intValue();
        }

        private static boolean optionalBoolean(JsonNode node, String field, boolean fallback) {
            JsonNode value = node.get(field);
            if (value == null) {
                return fallback;
            }
            if (!value.isBoolean()) {
                throw new IllegalArgumentException("'" + field + "' must be a boolean");
            }
            return value.booleanValue();
        }
    }

    /** Enforce the method and query allowlists before delegating accepted requests. */
    static final class BffHandler implements HttpHandler {
        private final BffParameterPolicy policy;
        private final HttpHandler proxyHandler;
        private final Set<String> disabledMethods;

        BffHandler(BffParameterPolicy policy, HttpHandler proxyHandler) {
            this(policy, proxyHandler, Set.of());
        }

        BffHandler(BffParameterPolicy policy, HttpHandler proxyHandler, Set<String> disabledMethods) {
            this.policy = policy;
            this.proxyHandler = proxyHandler;
            this.disabledMethods = disabledMethods;
        }

        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            String path = exchange.getRequestURI().getRawPath();
            boolean localHealthCheck = "GET".equals(method)
                    && ("/healthz".equals(path) || "/healthcheck".equals(path));
            boolean corsPreflight = policy.cors.enabled
                    && "OPTIONS".equals(method)
                    && exchange.getRequestHeaders().getFirst("Origin") != null
                    && exchange.getRequestHeaders().getFirst("Access-Control-Request-Method") != null;
            if (!localHealthCheck && !policy.allowsPath(path)) {
                App.writeJson(exchange, 404, "{\"error\":\"URL path is not allowed\"}");
                exchange.close();
                return;
            }
            if (!localHealthCheck && !corsPreflight
                    && (!policy.allowedMethods.contains(method) || disabledMethods.contains(method))) {
                exchange.getResponseHeaders().set("Allow", allowedMethodsHeader());
                App.writeJson(exchange, 405,
                        "{\"error\":\"Method not allowed\",\"method\":\"" + App.jsonEscape(method) + "\"}");
                exchange.close();
                return;
            }

            String rejection = policy.validate(exchange.getRequestURI().getRawQuery());
            if (rejection != null) {
                App.writeJson(exchange, 400, "{\"error\":\"" + App.jsonEscape(rejection) + "\"}");
                exchange.close();
                return;
            }
            proxyHandler.handle(exchange);
        }

        private String allowedMethodsHeader() {
            StringBuilder result = new StringBuilder();
            for (String method : policy.allowedMethods) {
                if (disabledMethods.contains(method)) {
                    continue;
                }
                if (result.length() > 0) {
                    result.append(",");
                }
                result.append(method);
            }
            return result.toString();
        }
    }
}
