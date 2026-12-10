package com.harcor.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class BffHttpMethodTest {
    @Test
    void passesGetPostAndDeleteThroughToTheProxyHandler() throws Exception {
        AppBff.BffParameterPolicy policy =
                AppBff.BffParameterPolicy.load(Path.of("allowed.json"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new AppBff.BffHandler(policy, exchange -> {
            String requestBody = new String(
                    exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] response = (exchange.getRequestMethod() + "|" + requestBody)
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(response);
            }
        }));
        server.start();

        HttpClient client = HttpClient.newHttpClient();
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/select?q=books");
            List<String[]> methods = List.of(
                    new String[]{"GET", ""},
                    new String[]{"POST", "search request"},
                    new String[]{"DELETE", "delete request"});

            for (String[] method : methods) {
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .method(method[0], method[1].isEmpty()
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(method[1]))
                        .build();
                HttpResponse<String> response = client.send(
                        request, HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(), method[0] + " should reach the delegate");
                assertEquals(method[0] + "|" + method[1], response.body());
            }

            HttpRequest unsupportedRequest = HttpRequest.newBuilder(uri)
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> unsupportedResponse = client.send(
                    unsupportedRequest, HttpResponse.BodyHandlers.ofString());
            assertEquals(405, unsupportedResponse.statusCode());
            assertEquals("GET,POST,DELETE,OPTIONS",
                    unsupportedResponse.headers().firstValue("Allow").orElse(null));
            assertEquals("{\"error\":\"Method not allowed\",\"method\":\"PUT\"}",
                    unsupportedResponse.body());

            for (String path : List.of("/", "/selective", "/solr/easy/select")) {
                HttpRequest disallowedPathRequest = HttpRequest.newBuilder(
                                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                        .GET()
                        .build();
                HttpResponse<String> disallowedPathResponse = client.send(
                        disallowedPathRequest, HttpResponse.BodyHandlers.ofString());
                assertEquals(404, disallowedPathResponse.statusCode(), path + " should be rejected");
                assertEquals("{\"error\":\"URL path is not allowed\"}", disallowedPathResponse.body());
            }

            HttpRequest healthRequest = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/healthcheck"))
                    .GET()
                    .build();
            HttpResponse<String> healthResponse = client.send(
                    healthRequest, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, healthResponse.statusCode(),
                    "the local health endpoint should remain available outside the configured prefixes");
        } finally {
            server.stop(0);
        }
    }
}
