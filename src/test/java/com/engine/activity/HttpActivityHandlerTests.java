package com.engine.activity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

class HttpActivityHandlerTests {
    @Test
    void stalledBodyAndInterruptionCancelTheExchange() {
        var stalled = new CompletableFuture<HttpResponse<String>>();
        assertThatThrownBy(() -> HttpActivityHandler.awaitBody(stalled, Duration.ofMillis(5)))
                .isInstanceOf(HttpTimeoutException.class);
        assertThat(stalled.isCancelled()).isTrue();

        var interrupted = new CompletableFuture<HttpResponse<String>>();
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> HttpActivityHandler.awaitBody(interrupted, Duration.ofSeconds(1)))
                    .isInstanceOf(InterruptedException.class);
            assertThat(interrupted.isCancelled()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void exactAllowlistDefaultsToDeny() {
        String url = "https://example.org/api";
        var handler = new HttpActivityHandler("", JsonMapper.builder().build());
        assertThatThrownBy(() -> handler.validate(Map.of("url", url)))
                .isInstanceOf(IllegalArgumentException.class);
        var allowed = new HttpActivityHandler(url, JsonMapper.builder().build());
        allowed.validate(Map.of("url", url));
        assertThatThrownBy(() -> allowed.validate(Map.of("url", url + "/other")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> allowed.validate(Map.of("url", url, "method", "CONNECT")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sendsIdempotencyKeyAndNeverFollowsRedirects() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var key = new AtomicReference<String>();
        var calls = new AtomicInteger();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/target", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                key.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                byte[] body = "{\"value\":1}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/redirect", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Location", url + "/target");
                exchange.sendResponseHeaders(307, -1);
            }
        });
        server.start();
        try {
            var handler = new HttpActivityHandler(url + "/target," + url + "/redirect", JsonMapper.builder().build());
            assertThat(handler.execute(Map.of("url", url + "/target"), "stable")).containsEntry("value", 1);
            assertThat(key.get()).isEqualTo("stable");
            assertThatThrownBy(() -> handler.execute(Map.of("url", url + "/redirect"), "stable"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            server.stop(0);
        }
    }
}
