package com.engine.activity;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Component
public class HttpActivityHandler implements ActivityHandler {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final Set<String> allowedUrls;
    private final ObjectMapper mapper;

    public HttpActivityHandler(@Value("${workflow.http.allowed-urls:}") String urls, ObjectMapper mapper) {
        this.mapper = mapper;
        this.allowedUrls = Arrays.stream(urls.split(",")).map(String::strip)
                .filter(url -> !url.isEmpty()).collect(Collectors.toUnmodifiableSet());
        for (String url : allowedUrls) {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                    || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
                throw new IllegalArgumentException("Invalid HTTP_CALL destination in workflow.http.allowed-urls");
            }
        }
    }

    @Override
    public String getActivityName() {
        return "HTTP_CALL";
    }

    @Override
    public void validate(Map<String, Object> input) {
        if (input == null || !(input.get("url") instanceof String url) || !allowedUrls.contains(url)) {
            throw new IllegalArgumentException("HTTP_CALL destination is not allowed");
        }
        if (!METHODS.contains(method(input))) {
            throw new IllegalArgumentException("Unsupported HTTP_CALL method");
        }
    }

    private String method(Map<String, Object> input) {
        return String.valueOf(input.getOrDefault("method", "POST")).toUpperCase(Locale.ROOT);
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> input, String idempotencyKey)
            throws IOException, InterruptedException {
        // Recheck after variable resolution and when recovering tasks created under older configuration.
        validate(input);
        var body = input.get("body") == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(input.get("body")));
        HttpRequest request = HttpRequest.newBuilder(URI.create((String) input.get("url")))
                .timeout(TIMEOUT)
                .method(method(input), body)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .build();
        HttpResponse<String> response = awaitBody(client.sendAsync(request, HttpResponse.BodyHandlers.ofString()), TIMEOUT);
        int status = response.statusCode();
        if (status == 408 || status == 429 || status >= 500) {
            throw new IOException("Transient HTTP response " + status);
        }
        if (status < 200 || status >= 300) {
            throw new IllegalArgumentException("Unexpected HTTP response " + status);
        }
        return response.body().isBlank() ? Map.of() : mapper.readValue(response.body(), new TypeReference<>() {});
    }

    // Bound the whole exchange, including a body that stalls after the headers arrive.
    static HttpResponse<String> awaitBody(CompletableFuture<HttpResponse<String>> response, Duration timeout)
            throws IOException, InterruptedException {
        try {
            return response.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            response.cancel(true);
            throw new HttpTimeoutException("HTTP_CALL timed out");
        } catch (InterruptedException interrupted) {
            response.cancel(true);
            throw interrupted;
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IllegalStateException("HTTP_CALL failed", failed.getCause());
        }
    }
}
