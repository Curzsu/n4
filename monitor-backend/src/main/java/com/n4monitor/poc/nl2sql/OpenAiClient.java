package com.n4monitor.poc.nl2sql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class OpenAiClient {
    private static final long[] RATE_LIMIT_BACKOFF_SECONDS = {15, 30, 60};

    record Answer(String text, Integer tokens) { }

    static final class HttpFailure extends IOException {
        private final int status;
        private final long retryDelaySeconds;

        private HttpFailure(String path, HttpResponse<?> response) {
            super(path + " returned HTTP " + response.statusCode());
            status = response.statusCode();
            retryDelaySeconds = response.headers().firstValue("Retry-After")
                    .filter(value -> value.matches("\\d{1,9}")).map(Long::parseLong)
                    .orElse(0L);
        }
    }

    private record Endpoint(String baseUrl, String key, String model) {
        private Endpoint {
            baseUrl = baseUrl.replaceAll("/+$", "");
        }

        void requireModel(String setting) {
            if (baseUrl.isBlank() || model.isBlank()) {
                throw new IllegalArgumentException("Missing BASE_URL or " + setting + " in .env");
            }
        }
    }

    private final ObjectMapper json;
    private final Endpoint chat;
    private final Endpoint embedding;
    private final long chatIntervalNanos;
    private long nextChatStart = System.nanoTime();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    OpenAiClient(Environment environment, ObjectMapper json, long delayMs) {
        this.json = json;
        if (delayMs < 0 || delayMs > 60_000) {
            throw new IllegalArgumentException("Chat delay must be between 0 and 60000 milliseconds");
        }
        chatIntervalNanos = TimeUnit.MILLISECONDS.toNanos(delayMs);
        String base = environment.getProperty("BASE_URL", "");
        String key = environment.getProperty("API_KEY", "");
        String embeddingBase = environment.getProperty("EMBEDDING_BASE_URL", "");
        String embeddingKey = environment.getProperty("EMBEDDING_API_KEY", "");
        chat = new Endpoint(base, key, environment.getProperty("MODEL", ""));
        embedding = new Endpoint(embeddingBase.isBlank() ? base : embeddingBase,
                embeddingKey.isBlank() && embeddingBase.isBlank() ? key : embeddingKey,
                environment.getProperty("EMBEDDING_MODEL", ""));
        chat.requireModel("MODEL");
        embedding.requireModel("EMBEDDING_MODEL");
    }

    String embeddingIdentity() {
        return embedding.baseUrl() + "\n" + embedding.model();
    }

    void awaitChatSlot() throws InterruptedException {
        long remaining = nextChatStart - System.nanoTime();
        if (remaining > 0) {
            Thread.sleep(Duration.ofNanos(remaining));
        }
    }

    boolean scheduleRetry(HttpFailure failure, int retries) {
        long delaySeconds = retryDelaySeconds(failure.status, retries, failure.retryDelaySeconds);
        if (delaySeconds < 0) {
            return false;
        }
        nextChatStart = Math.max(nextChatStart, System.nanoTime() + TimeUnit.SECONDS.toNanos(delaySeconds));
        System.err.printf("Chat request returned HTTP %d, scheduling retry %d after at least %d seconds.%n",
                failure.status, retries + 1, delaySeconds);
        return true;
    }

    static long retryDelaySeconds(int status, int retries, long retryAfterSeconds) {
        if (status == 429 && retries < RATE_LIMIT_BACKOFF_SECONDS.length) {
            return Math.max(RATE_LIMIT_BACKOFF_SECONDS[retries], retryAfterSeconds);
        }
        if (status == 503 && retries < 2) {
            return Math.max(3L, retryAfterSeconds);
        }
        return -1;
    }

    List<double[]> embeddings(List<String> input) throws IOException, InterruptedException {
        JsonNode response = post(embedding, "/embeddings", Map.of(
                "model", embedding.model(), "input", input, "encoding_format", "float"));
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() != input.size()) {
            throw new IOException("Unexpected embedding count");
        }
        double[][] vectors = new double[input.size()][];
        for (JsonNode item : data) {
            int index = item.path("index").asInt(-1);
            if (index < 0 || index >= input.size() || vectors[index] != null) {
                throw new IOException("Invalid embedding index");
            }
            vectors[index] = json.treeToValue(item.path("embedding"), double[].class);
        }
        return Arrays.asList(vectors);
    }

    Answer generate(String system, String user) throws IOException, InterruptedException {
        return generate(List.of(
                Map.of("role", "system", "content", system),
                Map.of("role", "user", "content", user)));
    }

    Answer generate(List<Map<String, String>> messages) throws IOException, InterruptedException {
        JsonNode response;
        try {
            response = post(chat, "/chat/completions", Map.of("model", chat.model(), "temperature", 0,
                    "messages", messages));
        } finally {
            nextChatStart = System.nanoTime() + chatIntervalNanos;
        }
        String text = response.path("choices").path(0).path("message").path("content").asText("");
        if (text.isBlank()) {
            throw new IOException("Chat completion returned no SQL");
        }
        JsonNode total = response.path("usage").path("total_tokens");
        return new Answer(text, total.isIntegralNumber() ? total.intValue() : null);
    }

    private JsonNode post(Endpoint endpoint, String path, Object body) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(endpoint.baseUrl() + path))
                .timeout(Duration.ofSeconds(60)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
        if (!endpoint.key().isBlank()) {
            request.header("Authorization", "Bearer " + endpoint.key());
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new HttpFailure(path, response);
        }
        return json.readTree(response.body());
    }
}
