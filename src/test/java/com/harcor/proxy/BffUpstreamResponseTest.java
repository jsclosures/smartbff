package com.harcor.proxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class BffUpstreamResponseTest {
    private static final String TARGET_URL_PROPERTY = "target.url";

    @Test
    void forwardsUpstreamBinaryResponseWithoutParsingOrChangingItsBody() throws Exception {
        byte[] targetBody = new byte[]{
                0x00, 0x01, (byte) 0x80, (byte) 0xff, 0x7f, 0x0a
        };
        AtomicReference<String> upstreamAccept = new AtomicReference<>();
        AtomicReference<String> upstreamUnlistedHeader = new AtomicReference<>();
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/", exchange -> {
            upstreamAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
            upstreamUnlistedHeader.set(exchange.getRequestHeaders().getFirst("X-Client-Secret"));
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.getResponseHeaders().set("X-Target-Response", "untouched");
            exchange.sendResponseHeaders(206, targetBody.length);
            try (var output = exchange.getResponseBody()) {
                output.write(targetBody);
            }
        });
        target.start();

        String previousTargetUrl = System.getProperty(TARGET_URL_PROPERTY);
        System.setProperty(TARGET_URL_PROPERTY,
                "http://127.0.0.1:" + target.getAddress().getPort());

        HttpServer bff = null;
        try {
            App.Config config = App.Config.fromEnvironment(false);
            AppBff.BffParameterPolicy bffPolicy =
                    AppBff.BffParameterPolicy.load(Path.of("allowed.json"));
            App.ProxyHandler proxyHandler = new App.ProxyHandler(
                    config, App.buildClient(config), bffPolicy.pagingPolicy(), bffPolicy.cors,
                    bffPolicy.forwardedRequestHeaders);
            bff = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            bff.createContext("/", new AppBff.BffHandler(bffPolicy, proxyHandler));
            bff.start();

            URI bffUri = URI.create("http://127.0.0.1:" + bff.getAddress().getPort() + "/select");
            HttpRequest request = HttpRequest.newBuilder(bffUri)
                    .header("Accept", "application/json")
                    .header("X-Client-Secret", "must-not-forward")
                    .GET()
                    .build();
            HttpResponse<byte[]> response = HttpClient.newHttpClient().send(
                    request, HttpResponse.BodyHandlers.ofByteArray());

            assertEquals(206, response.statusCode());
            assertArrayEquals(targetBody, response.body());
            assertEquals("application/octet-stream",
                    response.headers().firstValue("Content-Type").orElse(null));
            assertEquals("untouched",
                    response.headers().firstValue("X-Target-Response").orElse(null));
            assertEquals("application/json", upstreamAccept.get());
            assertNull(upstreamUnlistedHeader.get(),
                    "headers not named in allowed.json must not reach the target");
        } finally {
            if (bff != null) {
                bff.stop(0);
            }
            target.stop(0);
            if (previousTargetUrl == null) {
                System.clearProperty(TARGET_URL_PROPERTY);
            } else {
                System.setProperty(TARGET_URL_PROPERTY, previousTargetUrl);
            }
        }
    }
}
